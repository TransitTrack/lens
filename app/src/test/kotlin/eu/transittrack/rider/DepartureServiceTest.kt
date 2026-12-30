package eu.transittrack.rider

import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary

import eu.transittrack.avl.ingest.AvlFormat
import eu.transittrack.avl.match.AvlAssignmentMode
import eu.transittrack.avl.model.AvlFeed
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.avl.model.AvlFeedSourceKind
import eu.transittrack.avl.model.VehicleState
import eu.transittrack.avl.model.VehicleStateRepository
import eu.transittrack.gtfs.download.FeedDownloader
import eu.transittrack.gtfs.feed.FeedInput
import eu.transittrack.gtfs.feed.GtfsFeedService
import eu.transittrack.gtfs.ingest.IngestionService
import eu.transittrack.gtfs.model.RouteRepository
import eu.transittrack.gtfs.model.Trip
import eu.transittrack.gtfs.model.TripRepository
import eu.transittrack.gtfs.revision.RevisionDerivedRowsChangedEvent
import eu.transittrack.gtfs.revision.RevisionService
import eu.transittrack.gtfs.support.FixtureDownloader
import eu.transittrack.predict.PredictionAlgorithm
import eu.transittrack.predict.model.AvlStopCrossing
import eu.transittrack.predict.model.AvlStopCrossingRepository
import eu.transittrack.predict.model.VehiclePrediction
import eu.transittrack.predict.model.VehiclePredictionRepository
import eu.transittrack.rider.generated.model.RiderDeparture
import eu.transittrack.support.PostgresPerClassTest

/** Monday 2026-09-07, 07:55 in Warsaw. The agency `g` gets its live data from a feed with another code, `live`. */
@SpringBootTest(
    classes = [eu.transittrack.Application::class],
    properties = ["transittrack.rider.feeds.g.min-app-version=1.0.0", "transittrack.rider.live-cache-ttl=0s"],
)
@Import(DepartureServiceTest.Stub::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DepartureServiceTest(
    @Autowired val service: DepartureService,
    @Autowired val timetables: DayTimetableService,
    @Autowired val gate: RiderFeedGate,
    @Autowired val feedService: GtfsFeedService,
    @Autowired val ingestion: IngestionService,
    @Autowired val revisions: RevisionService,
    @Autowired val downloader: SwitchingDownloader,
    @Autowired val trips: TripRepository,
    @Autowired val routes: RouteRepository,
    @Autowired val avlFeeds: AvlFeedRepository,
    @Autowired val predictions: VehiclePredictionRepository,
    @Autowired val vehicles: VehicleStateRepository,
    @Autowired val crossings: AvlStopCrossingRepository,
    @Autowired val events: ApplicationEventPublisher,
) : PostgresPerClassTest() {
    class SwitchingDownloader : FeedDownloader {
        var fixture = "schedule-sample"

        override fun download(
            url: String,
            into: Path,
        ) = FixtureDownloader(fixture).download(url, into)
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Stub {
        @Bean
        @Primary
        fun dl() = SwitchingDownloader()

        @Bean
        @Primary
        fun testClock(): Clock = Clock.fixed(NOW, ZoneOffset.UTC)
    }

    @BeforeAll
    fun ingest() {
        truncateBeforeFixture()
        feedService.register(FeedInput("g", "G", null, "http://x/g.zip", null))
        ingestion.ingestBlocking("g")
    }

    /** Its predictions, vehicles and passes go with it. */
    @AfterTest
    fun removeLiveFeed() {
        avlFeeds.findByCode("live")?.let { avlFeeds.deleteById(it.id!!) }
    }

    private fun addLiveFeed() {
        avlFeeds.save(
            AvlFeed(
                code = "live", name = "Live", gtfsFeedCode = "g", url = "x", format = AvlFormat.GTFS_RT, pollIntervalSec = 15,
                assignmentMode = AvlAssignmentMode.TRUST_DESCRIPTOR, enabled = true, headers = null,
                source = AvlFeedSourceKind.CONFIG, createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
            ),
        )
    }

    private fun trip(tripId: String): Trip = trips.findByTripId(gate.open("g").revisionId, tripId)!!

    private fun predict(
        trip: Trip,
        stopPathIndex: Int,
        arrival: Instant,
        reportedAt: Instant,
        algorithm: PredictionAlgorithm = PredictionAlgorithm.SCHEDULE_ADHERENCE,
    ) = predictions.save(
        VehiclePrediction(
            feedCode = "live", vehicleId = "bus", tripRowId = trip.id!!, blockPk = null, tripPatternId = trip.tripPatternId!!,
            stopPathIndex = stopPathIndex, algorithm = algorithm, predictedArrivalTs = arrival, predictedDepartureTs = arrival,
            actualArrivalTs = null, actualDepartureTs = null, confidenceSec = 480, computedAt = reportedAt,
            serviceDate = LocalDate.of(2026, 9, 7),
        ),
    )

    private fun vehicle(
        trip: Trip,
        stopPathIndex: Int,
        reportedAt: Instant,
        stale: Boolean = false,
    ) = vehicles.save(
        VehicleState(
            feedCode = "live", vehicleId = "bus", vehicleLabel = "12", reportTs = reportedAt, lat = 51.1, lon = 17.0, bearing = null,
            speedMps = null, occupancyStatus = null, matched = true, stale = stale, consecutiveFailures = 0,
            revisionId = trip.revisionId, tripRowId = trip.id, blockPk = null, tripPatternId = trip.tripPatternId,
            stopPathIndex = stopPathIndex, distanceAlongTripM = null, scheduleAdherenceSec = null, snappedLat = null, snappedLon = null,
            updatedAt = reportedAt,
        ),
    )

    private fun departures(vararg stopIds: String): List<RiderDeparture> = service.departures(gate.open("g"), stopIds.toList()).departures

    private fun List<RiderDeparture>.tripIds() = map { it.tripId }

    @Test
    fun `feed without live data answers with the timetable`() {
        val answer = service.departures(gate.open("g"), listOf("S2"))

        assertThat(answer.serverTime).isEqualTo(NOW.toString())
        // T5 runs by frequency, so it has no clock time to show.
        assertThat(answer.departures.tripIds()).isEqualTo(listOf("T1", "T4", "T2"))
        val first = answer.departures.first()
        assertThat(first.live).isFalse()
        assertThat(first.expectedAt).isEqualTo("2026-09-07T06:10:00Z")
        assertThat(first.scheduledAt).isEqualTo("2026-09-07T06:10:00Z")
        assertThat(first.reportedAt).isNull()
        assertThat(first.marginSec).isEqualTo(120)
        assertThat(first.routeId).isEqualTo("RA")
        assertThat(first.directionId).isEqualTo(0)
        assertThat(first.headsign).isEqualTo("To S4")
    }

    @Test
    fun `one line alone can be asked for, without its stops counting as unknown`() {
        val all = departures("S2").groupBy { it.routeId }
        for ((routeId, expected) in all) {
            val answer = service.departures(gate.open("g"), listOf("S2"), routeId)
            assertThat(answer.departures.tripIds()).isEqualTo(expected.tripIds())
        }
        val none = service.departures(gate.open("g"), listOf("S2"), "nope")
        assertThat(none.departures).isEmpty()
        assertThat(none.unknownStopIds).isEmpty()
    }

    @Test
    fun `the day's timetable has what already left too, in the agency's time`() {
        val today = timetables.timetable(gate.open("g"), listOf("S2"), 0)

        assertThat(today.date).isEqualTo("2026-09-07")
        // 06:10 UTC is 08:10 in Warsaw.
        assertThat("08:10" in today.lines.single { it.headsign == "To S4" && it.routeId == "RA" }.times).isTrue()
        assertThat(timetables.timetable(gate.open("g"), listOf("S2"), 1).date).isEqualTo("2026-09-08")
    }

    @Test
    fun `trips ending at a stop are not departures there`() {
        assertThat(departures("S4").tripIds()).isEqualTo(listOf("T4"))
    }

    @Test
    fun `fresh prediction of the agency's live feed is shown`() {
        addLiveFeed()
        predict(trip("T1"), 1, Instant.parse("2026-09-07T06:13:00Z"), Instant.parse("2026-09-07T05:54:00Z"))

        val departure = departures("S2").first()

        assertThat(departure.tripId).isEqualTo("T1")
        assertThat(departure.live).isTrue()
        assertThat(departure.expectedAt).isEqualTo("2026-09-07T06:13:00Z")
        assertThat(departure.scheduledAt).isEqualTo("2026-09-07T06:10:00Z")
        assertThat(departure.reportedAt).isEqualTo("2026-09-07T05:54:00Z")
        // Nothing measured in this database: the cautious default for 18 minutes ahead.
        assertThat(departure.marginSec).isEqualTo(420)
    }

    @Test
    fun `prediction from an old report is not shown`() {
        addLiveFeed()
        predict(trip("T1"), 1, Instant.parse("2026-09-07T06:13:00Z"), Instant.parse("2026-09-07T05:44:00Z"))

        assertThat(departures("S2").first().live).isFalse()
    }

    @Test
    fun `prediction of another algorithm than the feed's first is not shown`() {
        addLiveFeed()
        predict(
            trip("T1"), 1, Instant.parse("2026-09-07T06:13:00Z"), Instant.parse("2026-09-07T05:54:00Z"),
            PredictionAlgorithm.HISTORICAL_AVERAGE,
        )

        assertThat(departures("S2").first().live).isFalse()
    }

    @Test
    fun `vehicle that already passed the stop is not listed`() {
        addLiveFeed()
        val trip = trip("T1")
        crossings.save(
            AvlStopCrossing(
                feedCode = "live", vehicleId = "bus", tripRowId = trip.id!!, tripPatternId = trip.tripPatternId!!, stopPathIndex = 1,
                observedAt = Instant.parse("2026-09-07T05:52:00Z"), observedTravelTimeSec = null, serviceId = "WK",
                tripStartSec = 28_800, routeId = "RA", directionId = 0, revisionId = trip.revisionId,
            ),
        )

        assertThat(departures("S2").tripIds()).isEqualTo(listOf("T4", "T2"))
    }

    @Test
    fun `vehicle beyond the stop is not listed, unless its position is old`() {
        addLiveFeed()
        val state = vehicle(trip("T1"), 2, Instant.parse("2026-09-07T05:54:00Z"))
        assertThat(departures("S2").tripIds()).isEqualTo(listOf("T4", "T2"))

        state.reportTs = Instant.parse("2026-09-06T05:54:00Z")
        vehicles.save(state)
        assertThat(departures("S2").tripIds()).isEqualTo(listOf("T1", "T4", "T2"))
    }

    @Test
    fun `unknown stops are named and the others still answered, once each`() {
        val answer = service.departures(gate.open("g"), listOf("S2", "nope", "S2"))

        assertThat(answer.unknownStopIds).isEqualTo(listOf("nope"))
        assertThat(answer.departures.tripIds()).isEqualTo(listOf("T1", "T4", "T2"))
    }

    @Test
    fun `hidden lines have no departures`() {
        val revisionId = gate.open("g").revisionId
        val route = routes.findByRouteId(revisionId, "RA")!!
        try {
            routes.save(route.apply { hidden = true })
            events.publishEvent(RevisionDerivedRowsChangedEvent(revisionId))
            assertThat(departures("S2")).isEmpty()
        } finally {
            routes.save(route.apply { hidden = false })
            events.publishEvent(RevisionDerivedRowsChangedEvent(revisionId))
        }
    }

    @Test
    fun `activation switches the timetable at once`() {
        val first = gate.open("g").revisionId
        assertThat(service.departures(gate.open("g"), listOf("S4")).unknownStopIds).isEmpty()
        try {
            downloader.fixture = "minimal-valid"
            ingestion.ingestBlocking("g")
            revisions.activate(gate.open("g").revisionId)

            assertThat(service.departures(gate.open("g"), listOf("S4")).unknownStopIds).isEqualTo(listOf("S4"))
        } finally {
            downloader.fixture = "schedule-sample"
            revisions.activate(first)
        }
    }

    private companion object {
        val NOW: Instant = Instant.parse("2026-09-07T05:55:00Z")
    }
}
