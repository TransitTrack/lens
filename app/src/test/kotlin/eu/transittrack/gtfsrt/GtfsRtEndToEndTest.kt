package eu.transittrack.gtfsrt

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test

import assertk.all
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.each
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotEmpty
import assertk.assertions.isTrue
import assertk.assertions.prop
import assertk.assertions.single
import com.google.transit.realtime.GtfsRealtime.FeedEntity
import com.google.transit.realtime.GtfsRealtime.FeedHeader
import com.google.transit.realtime.GtfsRealtime.FeedMessage
import com.google.transit.realtime.GtfsRealtime.Position
import com.google.transit.realtime.GtfsRealtime.TripUpdate.StopTimeUpdate
import com.google.transit.realtime.GtfsRealtime.VehicleDescriptor
import com.google.transit.realtime.GtfsRealtime.VehiclePosition
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

import eu.transittrack.avl.ingest.AvlFormat
import eu.transittrack.avl.ingest.AvlIngestService
import eu.transittrack.avl.match.AvlAssignmentMode
import eu.transittrack.avl.match.AvlMatchContextFactory
import eu.transittrack.avl.match.AvlMatchProcessor
import eu.transittrack.avl.model.AvlFeed
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.avl.model.AvlFeedSourceKind
import eu.transittrack.avl.model.AvlReportRowRepository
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
import eu.transittrack.predict.model.KalmanTravelTimeStateRepository
import eu.transittrack.predict.model.PredictionAccuracyRepository
import eu.transittrack.predict.model.TravelTimeObservationRepository
import eu.transittrack.predict.model.VehiclePredictionRepository
import eu.transittrack.support.PostgresPerClassTest

/**
 * AVL poll -> match -> predict -> GTFS-RT export over a real HTTP endpoint, on the setup of
 * `eu.transittrack.predict.PredictionEndToEndTest`: two polls of `bus-1` along `T1`, then the
 * TripUpdates / VehiclePositions feeds are fetched as protobuf with the clock still at the second poll.
 */
@SpringBootTest(
    classes = [eu.transittrack.Application::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "transittrack.avl.enabled=true",
        "transittrack.avl.match.match-interval-ms=3600000",
        // Reports go through the real HTTP source (real-time fetchedAt) but carry the fixture's
        // 2026-09-07 service date - exempt the test from the max-report-age filter.
        "transittrack.avl.ingest.max-report-age-hours=87600",
        "transittrack.predict.enabled=true",
        "transittrack.predict.run.interval-ms=3600000",
    ],
)
@Import(GtfsRtEndToEndTest.Stub::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class GtfsRtEndToEndTest(
    @LocalServerPort val port: Int,
    @Autowired val feedService: GtfsFeedService,
    @Autowired val ingestion: IngestionService,
    @Autowired val ingestService: AvlIngestService,
    @Autowired val processor: AvlMatchProcessor,
    @Autowired val predictionProcessor: PredictionProcessor,
    @Autowired val contextFactory: AvlMatchContextFactory,
    @Autowired val trips: TripRepository,
    @Autowired val feeds: AvlFeedRepository,
    @Autowired val reports: AvlReportRowRepository,
    @Autowired val vehicleStates: VehicleStateRepository,
    @Autowired val vehicleMatches: VehicleMatchRepository,
    @Autowired val vehiclePredictions: VehiclePredictionRepository,
    @Autowired val travelTimeObservations: TravelTimeObservationRepository,
    @Autowired val kalmanStates: KalmanTravelTimeStateRepository,
    @Autowired val predictionAccuracies: PredictionAccuracyRepository,
) : PostgresPerClassTest() {
    @MockitoBean
    lateinit var clock: Clock

    @TestConfiguration(proxyBeanMethods = false)
    class Stub {
        @Bean
        @Primary
        fun dl(): FeedDownloader = FixtureDownloader("schedule-sample")
    }

    private lateinit var server: MockWebServer
    private val http = HttpClient.newHttpClient()

    @BeforeAll
    fun setup() {
        truncateBeforeFixture()
        server = MockWebServer()
        server.start()

        feedService.register(FeedInput("g", "G", null, "http://x/g.zip", null))
        ingestion.ingestBlocking("g")

        feeds.save(
            AvlFeed(
                code = "mbta-vp", name = "MBTA", gtfsFeedCode = "g",
                url = server.url("/vp.pb").toString(), format = AvlFormat.GTFS_RT,
                pollIntervalSec = 15, assignmentMode = AvlAssignmentMode.FULL_INFERENCE,
                enabled = true, headers = null, source = AvlFeedSourceKind.CONFIG,
                createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
            ),
        )
    }

    @AfterAll
    fun cleanup() {
        server.shutdown()
        predictionAccuracies.deleteAll()
        vehiclePredictions.deleteAll()
        travelTimeObservations.deleteAll()
        kalmanStates.deleteAll()
        vehicleMatches.deleteAll()
        vehicleStates.deleteAll()
        reports.deleteAll()
        feeds.deleteAll()
    }

    private fun feedMessageBytes(
        pt: Point,
        epochSec: Long,
    ): ByteArray =
        FeedMessage
            .newBuilder()
            .setHeader(FeedHeader.newBuilder().setGtfsRealtimeVersion("2.0").setTimestamp(epochSec))
            .addEntity(
                FeedEntity
                    .newBuilder()
                    .setId("e")
                    .setVehicle(
                        VehiclePosition
                            .newBuilder()
                            .setVehicle(VehicleDescriptor.newBuilder().setId("bus-1"))
                            .setPosition(
                                Position
                                    .newBuilder()
                                    .setLatitude(pt.lat.toFloat())
                                    .setLongitude(pt.lon.toFloat()),
                            ).setTimestamp(epochSec),
                    ),
            ).build()
            .toByteArray()

    private fun fetch(path: String): HttpResponse<ByteArray> =
        http.send(
            HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).GET().build(),
            HttpResponse.BodyHandlers.ofByteArray(),
        )

    private fun StopTimeUpdate.times(): List<Long> =
        listOfNotNull(arrival.takeIf { hasArrival() }?.time, departure.takeIf { hasDeparture() }?.time)

    @Test
    fun `poll, match and predict, then read TripUpdates and VehiclePositions over GTFS-RT`() {
        val feedRow = feeds.findByCode("mbta-vp")!!
        val ctx = contextFactory.open(feedRow)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val geom = ctx.patternGeometry(trip.tripPatternId!!)!!
        val len = geom.line.lengthM
        val p25 = geom.line.pointAt(len * 0.25)
        val p60 = geom.line.pointAt(len * 0.60)
        val svcTs = { minute: Int ->
            LocalDate
                .of(2026, 9, 7)
                .atTime(8, minute)
                .atZone(ctx.zone)
                .toInstant()
        }

        server.enqueue(MockResponse().setBody(Buffer().write(feedMessageBytes(p25, svcTs(10).epochSecond))))
        whenever(clock.instant()).thenReturn(svcTs(10))
        assertThat(ingestService.pollOnce(feedRow)).isEqualTo(1)
        processor.processBatch()
        predictionProcessor.processBatch()

        server.enqueue(MockResponse().setBody(Buffer().write(feedMessageBytes(p60, svcTs(12).epochSecond))))
        whenever(clock.instant()).thenReturn(svcTs(12))
        assertThat(ingestService.pollOnce(feedRow)).isEqualTo(1)
        processor.processBatch()
        predictionProcessor.processBatch()

        val tripUpdates = fetch("/gtfs-rt/mbta-vp/trip-updates")
        assertThat(tripUpdates.statusCode()).isEqualTo(200)
        assertThat(tripUpdates.headers().firstValue("Content-Type").orElse("")).contains("application/x-protobuf")
        val tu = FeedMessage.parseFrom(tripUpdates.body())
        // bus-1 is on T1; T4 is the next trip of its block, predicted ahead and published too (see docs/gtfs-rt.md).
        assertThat(tu.entityList.map { it.id }).containsExactly("T1:20260907", "T4:20260907")
        assertThat(tu.entityList.filter { it.tripUpdate.trip.tripId == "T1" }).single().transform { it.tripUpdate }.all {
            prop("startDate") { it.trip.startDate }.isEqualTo("20260907")
            prop("vehicleId") { it.vehicle.id }.isEqualTo("bus-1")
        }
        // The next block trip is not yet served by the vehicle: no VehicleDescriptor (validator E047).
        assertThat(tu.entityList.filter { it.tripUpdate.trip.tripId == "T4" }).single().transform { it.tripUpdate.hasVehicle() }.isFalse()
        for (entity in tu.entityList) {
            val updates = entity.tripUpdate.stopTimeUpdateList
            assertThat(updates, entity.id).all {
                isNotEmpty()
                each { stu -> stu.transform { it.hasStopId() && it.hasStopSequence() }.isTrue() }
            }
            val times = updates.flatMap { it.times() }
            assertThat(times, entity.id).isNotEmpty()
            // Equal within one stop is fine; across consecutive stops times must strictly increase (validator E022).
            updates.zipWithNext().forEach { (a, b) ->
                assertThat(b.times().min(), entity.id).isGreaterThan(a.times().max())
            }
            updates.forEach { assertThat(it.times(), entity.id).isEqualTo(it.times().sorted()) }
        }

        val vehiclePositions = fetch("/gtfs-rt/mbta-vp/vehicle-positions")
        assertThat(vehiclePositions.statusCode()).isEqualTo(200)
        val vp = FeedMessage.parseFrom(vehiclePositions.body())
        assertThat(vp.entityList).single().all {
            prop("id") { it.id }.isEqualTo("bus-1")
            prop("tripId") { it.vehicle.trip.tripId }.isEqualTo("T1")
            prop("hasPosition") { it.vehicle.hasPosition() }.isTrue()
        }

        val debug = fetch("/gtfs-rt/mbta-vp/trip-updates?debug=true")
        assertThat(debug.statusCode()).isEqualTo(200)
        assertThat(String(debug.body())).contains("trip_id: \"T1\"")

        assertThat(fetch("/gtfs-rt/nope/trip-updates").statusCode()).isEqualTo(404)
    }
}
