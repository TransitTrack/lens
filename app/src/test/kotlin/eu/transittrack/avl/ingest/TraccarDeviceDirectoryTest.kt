package eu.transittrack.avl.ingest

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

import eu.transittrack.ProjectJson
import eu.transittrack.avl.AvlProperties

class TraccarDeviceDirectoryTest {
    private class MutableClock(
        var now: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = now

        fun advance(d: Duration) {
            now = now.plus(d)
        }
    }

    private lateinit var server: MockWebServer
    private val clock = MutableClock(Instant.parse("2026-12-06T10:00:00Z"))
    private val directory by lazy { TraccarDeviceDirectory(OkHttpClient(), ProjectJson, AvlProperties(), clock) }

    private val devicesBody =
        """[{"id":1,"name":"B-101","uniqueId":"3591","status":"online"},{"id":2,"name":"B-102","uniqueId":"3592"}]"""

    @BeforeTest
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @AfterTest
    fun stop() = server.shutdown()

    private fun feed(
        path: String = "/api/positions",
        code: String = "f",
        headers: Map<String, String>? = null,
    ) = FeedDescriptor(code = code, name = "F", url = server.url(path).toString(), format = AvlFormat.TRACCAR, headers = headers)

    private fun ok(body: String = devicesBody) = MockResponse().setBody(body).setHeader("Content-Type", "application/json")

    @Test
    fun `loads names from devices endpoint next to positions url`() {
        server.enqueue(ok())
        assertThat(directory.namesFor(feed())).isEqualTo(mapOf(1L to "B-101", 2L to "B-102"))
        assertThat(server.takeRequest().path).isEqualTo("/api/devices")
    }

    @Test
    fun `sends feed headers`() {
        server.enqueue(ok())
        directory.namesFor(feed(headers = mapOf("Authorization" to "Basic abc")))
        assertThat(server.takeRequest().getHeader("Authorization")).isEqualTo("Basic abc")
    }

    @Test
    fun `drops query string when resolving devices url`() {
        server.enqueue(ok())
        directory.namesFor(feed(path = "/api/positions?deviceId=5"))
        assertThat(server.takeRequest().path).isEqualTo("/api/devices")
    }

    @Test
    fun `does not refetch before refresh interval`() {
        server.enqueue(ok())
        directory.namesFor(feed())
        clock.advance(Duration.ofMinutes(9))
        directory.namesFor(feed())
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `refetches after refresh interval`() {
        server.enqueue(ok())
        server.enqueue(ok("""[{"id":3,"name":"B-103"}]"""))
        directory.namesFor(feed())
        clock.advance(Duration.ofMinutes(11))
        val second = directory.namesFor(feed())
        assertThat(server.requestCount).isEqualTo(2)
        assertThat(second).isEqualTo(mapOf(3L to "B-103"))
    }

    @Test
    fun `keeps previous map when refresh fails`() {
        server.enqueue(ok())
        server.enqueue(MockResponse().setResponseCode(500))
        val first = directory.namesFor(feed())
        clock.advance(Duration.ofMinutes(11))
        assertThat(directory.namesFor(feed())).isEqualTo(first)
    }

    @Test
    fun `returns empty map when first load fails`() {
        server.enqueue(MockResponse().setResponseCode(401))
        assertThat(directory.namesFor(feed())).isEmpty()
    }

    @Test
    fun `caches per feed code`() {
        server.enqueue(ok())
        server.enqueue(ok())
        directory.namesFor(feed(code = "a"))
        directory.namesFor(feed(code = "b"))
        assertThat(server.requestCount).isEqualTo(2)
    }
}
