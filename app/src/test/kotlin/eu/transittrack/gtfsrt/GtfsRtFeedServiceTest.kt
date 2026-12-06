package eu.transittrack.gtfsrt

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEqualTo
import com.google.transit.realtime.GtfsRealtime

import eu.transittrack.predict.PredictProperties

class GtfsRtFeedServiceTest {
    private class FakeSource : GtfsRtSnapshotSource {
        var calls = 0
        var failNext = false

        override fun load(feedCode: String): GtfsRtSnapshot {
            calls++
            if (failNext) {
                failNext = false
                throw GtfsRtUnavailableException("boom")
            }
            return GtfsRtSnapshot(emptyMap(), emptyMap(), emptyList(), emptyList())
        }
    }

    private val source = FakeSource()
    private val service = GtfsRtFeedService(
        source,
        GtfsRtProperties(cacheTtl = Duration.ofSeconds(5)),
        PredictProperties(),
        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
    )

    @Test
    fun `bytes are cached per feed and kind`() {
        service.bytes("f", GtfsRtKind.TRIP_UPDATES)
        service.bytes("f", GtfsRtKind.TRIP_UPDATES)
        assertThat(source.calls).isEqualTo(1)
        service.bytes("f", GtfsRtKind.VEHICLE_POSITIONS)
        assertThat(source.calls).isEqualTo(2)
    }

    @Test
    fun `bytes parse as feed message`() {
        val msg = GtfsRealtime.FeedMessage.parseFrom(service.bytes("f", GtfsRtKind.TRIP_UPDATES))
        assertThat(msg.header.gtfsRealtimeVersion).isEqualTo("2.0")
    }

    @Test
    fun `message bypasses cache`() {
        service.message("f", GtfsRtKind.TRIP_UPDATES)
        service.message("f", GtfsRtKind.TRIP_UPDATES)
        assertThat(source.calls).isEqualTo(2)
    }

    @Test
    fun `errors are not cached`() {
        source.failNext = true
        runCatching { service.bytes("f", GtfsRtKind.TRIP_UPDATES) }
        val msg = GtfsRealtime.FeedMessage.parseFrom(service.bytes("f", GtfsRtKind.TRIP_UPDATES))
        assertThat(msg.header.gtfsRealtimeVersion).isEqualTo("2.0")
        assertThat(source.calls).isEqualTo(2)
    }
}
