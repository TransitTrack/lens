package eu.transittrack

import kotlin.test.Test

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource

import eu.transittrack.avl.ingest.AvlFormat
import eu.transittrack.avl.match.AvlAssignmentMode

class FeedsPropertiesTest {
    private fun bind(map: Map<String, Any>): FeedsProperties =
        Binder(MapConfigurationPropertySource(map))
            .bind("transittrack.feed", FeedsProperties::class.java)
            .get()

    @Test
    fun `binds a schedule-only feed with defaults`() {
        val p = bind(
            mapOf(
                "transittrack.feed.feeds[0].code" to "wroclaw",
                "transittrack.feed.feeds[0].name" to "Wroclaw",
                "transittrack.feed.feeds[0].url" to "https://example.org/w.zip",
                "transittrack.feed.feeds[0].polling-cron" to "0 0 3 * * *",
            ),
        )
        assertThat(p.pruneConfigFeeds).isFalse()
        assertThat(p.feeds).hasSize(1)
        val f = p.feeds.single()
        assertThat(f.code).isEqualTo("wroclaw")
        assertThat(f.pollingCron).isEqualTo("0 0 3 * * *")
        assertThat(f.enabled).isTrue()
        assertThat(f.avl).isNull()
    }

    @Test
    fun `binds a feed with a nested avl block including enums and headers`() {
        val p = bind(
            mapOf(
                "transittrack.feed.prune-config-feeds" to "true",
                "transittrack.feed.feeds[0].code" to "mbta",
                "transittrack.feed.feeds[0].name" to "MBTA",
                "transittrack.feed.feeds[0].url" to "https://example.test/gtfs.zip",
                "transittrack.feed.feeds[0].avl.url" to "https://example.test/vp.pb",
                "transittrack.feed.feeds[0].avl.format" to "GTFS_RT",
                "transittrack.feed.feeds[0].avl.assignment-mode" to "DESCRIPTOR_THEN_INFER",
                "transittrack.feed.feeds[0].avl.poll-interval-sec" to "10",
                "transittrack.feed.feeds[0].avl.headers.x-api-key" to "secret",
            ),
        )
        assertThat(p.pruneConfigFeeds).isTrue()
        val avl = p.feeds.single().avl!!
        assertThat(avl.url).isEqualTo("https://example.test/vp.pb")
        assertThat(avl.format).isEqualTo(AvlFormat.GTFS_RT)
        assertThat(avl.assignmentMode).isEqualTo(AvlAssignmentMode.DESCRIPTOR_THEN_INFER)
        assertThat(avl.pollIntervalSec).isEqualTo(10)
        assertThat(avl.headers["x-api-key"]).isEqualTo("secret")
        assertThat(avl.name).isNull()
        assertThat(p.feeds.map { it.code }).containsExactly("mbta")
    }

    @Test
    fun `binds avl username and password into a basic auth header`() {
        val p = bind(
            mapOf(
                "transittrack.feed.feeds[0].code" to "op1",
                "transittrack.feed.feeds[0].name" to "Operator 1",
                "transittrack.feed.feeds[0].url" to "https://example.test/gtfs.zip",
                "transittrack.feed.feeds[0].avl.url" to "https://traccar.test/api/positions",
                "transittrack.feed.feeds[0].avl.format" to "TRACCAR",
                "transittrack.feed.feeds[0].avl.username" to "operator1",
                "transittrack.feed.feeds[0].avl.password" to "s3cret",
                "transittrack.feed.feeds[0].avl.headers.x-extra" to "1",
            ),
        )
        val headers = p.feeds
            .single()
            .avl!!
            .requestHeaders()
        assertThat(headers["Authorization"]).isEqualTo("Basic b3BlcmF0b3IxOnMzY3JldA==")
        assertThat(headers["x-extra"]).isEqualTo("1")
    }

    @Test
    fun `avl without credentials keeps headers as configured`() {
        val avl = FeedsProperties.AvlDef(url = "https://x.test", headers = mapOf("x-api-key" to "k"))
        assertThat(avl.requestHeaders()).isEqualTo(mapOf("x-api-key" to "k"))
    }

    @Test
    fun `avl username without password fails`() {
        assertFailure { FeedsProperties.AvlDef(url = "https://x.test", username = "operator1") }
    }

    @Test
    fun `avl credentials together with an authorization header fail`() {
        assertFailure {
            FeedsProperties.AvlDef(
                url = "https://x.test",
                username = "operator1",
                password = "s3cret",
                headers = mapOf("authorization" to "Bearer t"),
            )
        }
    }

    @Test
    fun `avl toString does not leak the password`() {
        val avl = FeedsProperties.AvlDef(url = "https://x.test", username = "operator1", password = "s3cret")
        assertThat(avl.toString()).doesNotContain("s3cret")
    }
}
