package eu.transittrack.rider

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

import eu.transittrack.gtfs.download.FeedDownloader
import eu.transittrack.gtfs.feed.FeedInput
import eu.transittrack.gtfs.feed.GtfsFeedService
import eu.transittrack.gtfs.ingest.IngestionService
import eu.transittrack.gtfs.support.FixtureDownloader
import eu.transittrack.support.PostgresPerClassTest

/** Two public agencies in different time zones and one that isn't public, on one server. */
@SpringBootTest(
    classes = [eu.transittrack.Application::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["transittrack.rider.feeds.g.min-app-version=1.0.0", "transittrack.rider.feeds.ny.min-app-version=2.0.0"],
)
@Import(RiderEndToEndTest.Stub::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RiderEndToEndTest(
    @LocalServerPort val port: Int,
    @Autowired val feedService: GtfsFeedService,
    @Autowired val ingestion: IngestionService,
) : PostgresPerClassTest() {
    @TestConfiguration(proxyBeanMethods = false)
    class Stub {
        @Bean
        @Primary
        fun dl(): FeedDownloader =
            object : FeedDownloader {
                override fun download(
                    url: String,
                    into: Path,
                ) = FixtureDownloader(url.substringAfterLast('/')).download(url, into)
            }

        @Bean
        @Primary
        fun testClock(): Clock = Clock.fixed(Instant.parse("2026-09-07T05:30:00Z"), ZoneOffset.UTC)
    }

    @BeforeAll
    fun ingest() {
        truncateBeforeFixture()
        for ((code, fixture) in listOf("g" to "schedule-sample", "ny" to "rider-new-york", "hidden" to "minimal-valid")) {
            feedService.register(FeedInput(code, code, null, "http://x/$fixture", null))
            ingestion.ingestBlocking(code)
        }
    }

    private fun send(path: String): HttpResponse<String> =
        HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://localhost:$port/rider/v1/$path")).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun json(path: String): JsonNode = JsonMapper().readTree(send(path).body())

    @Test
    fun `the same clock time is another instant in each agency's zone`() {
        assertThat(expectedAt("g", "S2")).contains("2026-09-07T06:10:00Z")
        assertThat(expectedAt("ny", "N2")).contains("2026-09-07T12:10:00Z")
        assertThat(json("ny/network")["timeZone"].asString()).isEqualTo("America/New_York")
        assertThat(json("ny/network")["minAppVersion"].asString()).isEqualTo("2.0.0")
    }

    private fun expectedAt(
        feedCode: String,
        stopId: String,
    ): List<String> = json("$feedCode/departures?stopIds=$stopId")["departures"].toList().map { it["expectedAt"].asString() }

    @Test
    fun `agencies never see each other's stops and lines`() {
        val answer = json("ny/departures?stopIds=S1")

        assertThat(answer["departures"].toList()).isEmpty()
        assertThat(answer["unknownStopIds"].toList().map { it.asString() }).isEqualTo(listOf("S1"))
        assertThat(send("ny/routes/RA").statusCode()).isEqualTo(404)
    }

    @Test
    fun `an agency that isn't listed is not found anywhere`() {
        for (path in listOf("network", "geometry", "routes/R1", "departures?stopIds=S1", "vehicles?routeIds=R1")) {
            assertThat(send("hidden/$path").statusCode()).isEqualTo(404)
        }
    }
}
