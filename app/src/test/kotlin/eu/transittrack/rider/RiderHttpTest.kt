package eu.transittrack.rider

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.zip.GZIPInputStream
import kotlin.jvm.optionals.getOrNull
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary

import eu.transittrack.gtfs.download.FeedDownloader
import eu.transittrack.gtfs.feed.FeedInput
import eu.transittrack.gtfs.feed.GtfsFeedService
import eu.transittrack.gtfs.ingest.IngestionService
import eu.transittrack.gtfs.support.FixtureDownloader
import eu.transittrack.support.PostgresPerClassTest

/** What a phone gets over HTTP: revalidation, compression, access from another origin, errors. */
@SpringBootTest(
    classes = [eu.transittrack.Application::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["transittrack.rider.feeds.g.min-app-version=1.0.0"],
)
@Import(RiderHttpTest.Stub::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RiderHttpTest(
    @LocalServerPort val port: Int,
    @Autowired val feedService: GtfsFeedService,
    @Autowired val ingestion: IngestionService,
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

    private fun send(
        path: String,
        method: String = "GET",
        vararg headers: Pair<String, String>,
    ): HttpResponse<ByteArray> {
        val request = HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).method(method, HttpRequest.BodyPublishers.noBody())
        headers.forEach { (name, value) -> request.header(name, value) }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun HttpResponse<*>.header(name: String): String? = headers().firstValue(name).getOrNull()

    @Test
    fun `network and geometry are revalidated, not downloaded again`() {
        for (path in listOf("/rider/v1/g/network", "/rider/v1/g/geometry")) {
            val first = send(path)
            assertThat(first.statusCode()).isEqualTo(200)
            assertThat(first.header("Cache-Control")).isEqualTo("no-cache")
            val etag = first.header("ETag")
            assertThat(etag).isNotNull()

            val second = send(path, headers = arrayOf("If-None-Match" to etag!!))
            assertThat(second.statusCode()).isEqualTo(304)
            assertThat(second.body().size).isEqualTo(0)
        }
    }

    @Test
    fun `geometry is gzipped GeoJSON`() {
        val response = send("/rider/v1/g/geometry")

        assertThat(response.header("Content-Type")).isEqualTo("application/geo+json")
        assertThat(response.header("Content-Encoding")).isEqualTo("gzip")
        val json = GZIPInputStream(response.body().inputStream()).bufferedReader().readText()
        assertThat(json).contains("\"FeatureCollection\"")
    }

    @Test
    fun `the timetable of a stop is given for a week, and no further`() {
        assertThat(send("/rider/v1/g/timetable?stopIds=S2").statusCode()).isEqualTo(200)
        val lastDay = send("/rider/v1/g/timetable?stopIds=S2&day=6")
        assertThat(lastDay.statusCode()).isEqualTo(200)
        assertThat(lastDay.header("Cache-Control")).isEqualTo("no-store")
        assertThat(send("/rider/v1/g/timetable?stopIds=S2&day=7").statusCode()).isEqualTo(400)
        assertThat(send("/rider/v1/g/timetable?stopIds=").statusCode()).isEqualTo(400)
    }

    @Test
    fun `an app on another origin may read`() {
        val response = send("/rider/v1/g/network", headers = arrayOf("Origin" to "capacitor://localhost"))

        assertThat(response.header("Access-Control-Allow-Origin")).isEqualTo("*")
        assertThat(response.header("Access-Control-Allow-Credentials")).isNull()
        assertThat(response.header("Access-Control-Expose-Headers")).isEqualTo("Date")
    }

    @Test
    fun `another origin may not write`() {
        val response =
            send(
                "/rider/v1/g/network",
                "OPTIONS",
                "Origin" to "https://example.org",
                "Access-Control-Request-Method" to "POST",
            )

        assertThat(response.statusCode()).isEqualTo(403)
    }

    @Test
    fun `the dispatcher API stays closed to other origins`() {
        val response = send("/api/v1/feeds", headers = arrayOf("Origin" to "https://example.org"))

        assertThat(response.header("Access-Control-Allow-Origin")).isNull()
    }

    @Test
    fun `unknown agency and unknown line are not found problems`() {
        for (path in listOf("/rider/v1/unknown/network", "/rider/v1/unknown/geometry", "/rider/v1/g/routes/nope")) {
            val response = send(path)
            assertThat(response.statusCode()).isEqualTo(404)
            assertThat(response.header("Content-Type")!!).contains("application/problem+json")
        }
    }

    @Test
    fun `departures are never stored and carry only what riders need`() {
        val response = send("/rider/v1/g/departures?stopIds=S2,S3")

        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.header("Cache-Control")).isEqualTo("no-store")
        assertThat(response.header("ETag")).isNull()
        val body = String(response.body())
        assertThat(body).contains("\"serverTime\"")
        for (internal in listOf("confidence", "tripRowId", "block", "vehicle")) {
            assertThat(body.contains(internal, ignoreCase = true)).isEqualTo(false)
        }
    }

    @Test
    fun `departures need between 1 and 30 platforms`() {
        val tooMany = (1..31).joinToString(",") { "S$it" }
        for (query in listOf("", "?stopIds=", "?stopIds=$tooMany")) {
            val response = send("/rider/v1/g/departures$query")
            assertThat(response.statusCode()).isEqualTo(400)
            assertThat(response.header("Content-Type")!!).contains("application/problem+json")
        }
        assertThat(String(send("/rider/v1/g/departures?stopIds=$tooMany").body())).contains("at most 30")
        assertThat(send("/rider/v1/unknown/departures?stopIds=S2").statusCode()).isEqualTo(404)
    }

    @Test
    fun `vehicles are never stored, and are asked for all lines or 1 to 20`() {
        for (query in listOf("", "?routeIds=RA")) {
            val response = send("/rider/v1/g/vehicles$query")
            assertThat(response.statusCode()).isEqualTo(200)
            assertThat(response.header("Cache-Control")).isEqualTo("no-store")
            assertThat(String(response.body())).isEqualTo("[]")
        }

        val tooMany = (1..21).joinToString(",") { "R$it" }
        for (query in listOf("?routeIds=", "?routeIds=$tooMany")) {
            assertThat(send("/rider/v1/g/vehicles$query").statusCode()).isEqualTo(400)
        }
    }
}
