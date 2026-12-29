package eu.transittrack.rider

import java.util.zip.GZIPInputStream
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary

import eu.transittrack.gtfs.download.FeedDownloader
import eu.transittrack.gtfs.feed.FeedInput
import eu.transittrack.gtfs.feed.GtfsFeedService
import eu.transittrack.gtfs.ingest.IngestionService
import eu.transittrack.gtfs.model.RouteRepository
import eu.transittrack.gtfs.revision.RevisionDerivedRowsChangedEvent
import eu.transittrack.gtfs.support.FixtureDownloader
import eu.transittrack.support.PostgresPerClassTest

@SpringBootTest(
    classes = [eu.transittrack.Application::class],
    properties = ["transittrack.rider.feeds.g.min-app-version=1.2.0"],
)
@Import(RiderNetworkServiceTest.Stub::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RiderNetworkServiceTest(
    @Autowired val service: RiderNetworkService,
    @Autowired val gate: RiderFeedGate,
    @Autowired val feedService: GtfsFeedService,
    @Autowired val ingestion: IngestionService,
    @Autowired val routes: RouteRepository,
    @Autowired val events: ApplicationEventPublisher,
) : PostgresPerClassTest() {
    @TestConfiguration(proxyBeanMethods = false)
    class Stub {
        @Bean
        @Primary
        fun dl(): FeedDownloader = FixtureDownloader("schedule-sample")
    }

    @BeforeAll
    fun ingest() {
        truncateBeforeFixture()
        feedService.register(FeedInput("g", "G", null, "http://x/g.zip", null))
        ingestion.ingestBlocking("g")
    }

    @Test
    fun `network has the agency, its lines and every stop with the lines calling there`() {
        val network = service.network(gate.open("g"))

        assertThat(network.agencyName).isEqualTo("Sample")
        assertThat(network.timeZone).isEqualTo("Europe/Warsaw")
        assertThat(network.minAppVersion).isEqualTo("1.2.0")
        val route = network.routes.single()
        assertThat(route.routeId).isEqualTo("RA")
        assertThat(route.shortName).isEqualTo("A")
        assertThat(route.type).isEqualTo(3)
        assertThat(network.stops.map { it.id }).containsExactlyInAnyOrder("S1", "S2", "S3", "S4")
        network.stops.forEach { stop -> assertThat(stop.platforms.single().routeIds).isEqualTo(listOf("RA")) }
    }

    @Test
    fun `route lists the stops of each variant, most frequent first`() {
        val patterns = service.route(gate.open("g"), "RA")!!.patterns

        assertThat(patterns.map { it.tripCount }).isEqualTo(patterns.map { it.tripCount }.sortedDescending())
        assertThat(patterns.first().tripCount).isEqualTo(2)
        assertThat(patterns.first().directionId).isEqualTo(0)
        assertThat(patterns.first().stopIds).isEqualTo(listOf("S1", "S2", "S3", "S4"))
        assertThat(patterns.map { it.stopIds }).containsExactlyInAnyOrder(
            listOf("S1", "S2", "S3", "S4"),
            listOf("S1", "S3", "S4"),
            listOf("S4", "S3", "S2", "S1"),
            listOf("S1", "S2"),
        )
    }

    @Test
    fun `an unknown route is null`() {
        assertThat(service.route(gate.open("g"), "nope")).isNull()
    }

    private fun geometry(): String = GZIPInputStream(service.geometry(gate.open("g")).inputStream()).bufferedReader().readText()

    @Test
    fun `geometry has the lines and stops of the network and no others`() {
        val revisionId = gate.open("g").revisionId
        assertThat(geometry()).contains("\"routeId\":\"RA\"")
        assertThat(geometry()).contains("\"stopId\":\"S1\"")

        val route = routes.findByRouteId(revisionId, "RA")!!
        try {
            routes.save(route.apply { hidden = true })
            events.publishEvent(RevisionDerivedRowsChangedEvent(revisionId))

            assertThat(geometry()).doesNotContain("RA")
            assertThat(geometry()).doesNotContain("S1")
        } finally {
            routes.save(route.apply { hidden = false })
            events.publishEvent(RevisionDerivedRowsChangedEvent(revisionId))
        }
    }

    @Test
    fun `geometry is built once per timetable`() {
        val feed = gate.open("g")

        assertThat(service.geometry(feed)).isSameInstanceAs(service.geometry(feed))
    }
}
