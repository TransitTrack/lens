package eu.transittrack.avl.ingest

import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isCloseTo
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

import eu.transittrack.ProjectJson
import eu.transittrack.avl.AvlProperties
import eu.transittrack.avl.feed.Payload

class TraccarVehiclePositionDecoderTest {
    private lateinit var server: MockWebServer
    private lateinit var decoder: TraccarVehiclePositionDecoder
    private lateinit var feed: FeedDescriptor

    private val base =
        """{"id":1,"deviceId":7,"protocol":"teltonika","serverTime":"2026-12-06T10:15:31.000+00:00",""" +
            """"deviceTime":"2026-12-06T10:15:30.000+00:00","fixTime":"2026-12-06T10:15:30.000+00:00",""" +
            """"outdated":false,"valid":true,"latitude":45.75,"longitude":21.23,"altitude":90.0,"speed":10.0,""" +
            """"course":180.0,"address":null,"accuracy":0.0,"attributes":{"totalDistance":1234.5}}"""

    @BeforeTest
    fun start() {
        server = MockWebServer()
        server.enqueue(MockResponse().setBody("""[{"id":7,"name":"B-107"}]"""))
        server.start()
        feed = FeedDescriptor(
            code = "f", name = "F", url = server.url("/api/positions").toString(), format = AvlFormat.TRACCAR, headers = null,
        )
        decoder = TraccarVehiclePositionDecoder(
            ProjectJson,
            TraccarDeviceDirectory(OkHttpClient(), ProjectJson, AvlProperties()),
            AvlProperties(),
        )
    }

    @AfterTest
    fun stop() = server.shutdown()

    private fun decode(body: String) =
        decoder.decode(Payload(body.toByteArray(), "application/json", Instant.parse("2026-12-06T10:16:00Z")), feed)

    @Test
    fun `maps a traccar position`() {
        val reports = decode("[$base]")
        assertThat(reports).hasSize(1)
        val r = reports.single()
        assertThat(r.speedMps).isNotNull().isCloseTo(5.14444, 1e-6)
        assertThat(r.copy(speedMps = null)).isEqualTo(
            AvlReport(
                vehicleId = "7",
                vehicleLabel = "B-107",
                ts = Instant.parse("2026-12-06T10:15:30Z"),
                lat = 45.75,
                lon = 21.23,
                bearing = 180.0,
                speedMps = null,
                odometerM = null,
            ),
        )
    }

    @Test
    fun `drops invalid and outdated positions`() {
        val invalid = base.replace("\"valid\":true", "\"valid\":false")
        val outdated = base.replace("\"outdated\":false", "\"outdated\":true")
        assertThat(decode("[$base,$invalid,$outdated]")).hasSize(1)
    }

    @Test
    fun `unknown device gets null label`() {
        val r = decode("[${base.replace("\"deviceId\":7", "\"deviceId\":99")}]").single()
        assertThat(r.vehicleId).isEqualTo("99")
        assertThat(r.vehicleLabel).isNull()
    }

    @Test
    fun `zero course and speed are kept`() {
        val r = decode("[${base.replace("\"speed\":10.0", "\"speed\":0.0").replace("\"course\":180.0", "\"course\":0.0")}]").single()
        assertThat(r.bearing).isEqualTo(0.0)
        assertThat(r.speedMps).isEqualTo(0.0)
    }

    @Test
    fun `empty array yields no reports`() {
        assertThat(decode("[]")).isEmpty()
    }

    @Test
    fun `parked device with old fix time is dropped`() {
        val parked = base
            .replace("\"deviceId\":7", "\"deviceId\":8")
            .replace("\"fixTime\":\"2026-12-06T10:15:30.000+00:00\"", "\"fixTime\":\"2026-12-01T22:00:00.000+00:00\"")
        assertThat(decode("[$base,$parked]").map { it.vehicleId }).isEqualTo(listOf("7"))
    }

    @Test
    fun `offset without colon parses`() {
        val r = decode("[${base.replace("\"fixTime\":\"2026-12-06T10:15:30.000+00:00\"", "\"fixTime\":\"2026-12-06T12:15:30.000+0200\"")}]")
            .single()
        assertThat(r.ts).isEqualTo(Instant.parse("2026-12-06T10:15:30Z"))
    }

    @Test
    fun `unparseable fix time skips only that position`() {
        val bad = base
            .replace("\"deviceId\":7", "\"deviceId\":8")
            .replace("2026-12-06T10:15:30.000+00:00\",\"outdated", "yesterday\",\"outdated")
        assertThat(decode("[$base,$bad]").map { it.vehicleId }).isEqualTo(listOf("7"))
    }

    @Test
    fun `malformed json throws`() {
        assertFailure { decode("""{"oops":""") }
    }
}
