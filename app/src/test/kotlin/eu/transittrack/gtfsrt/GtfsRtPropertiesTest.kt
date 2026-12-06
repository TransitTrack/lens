package eu.transittrack.gtfsrt

import java.time.Duration
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource

class GtfsRtPropertiesTest {
    private fun bind(map: Map<String, Any>): GtfsRtProperties =
        Binder(MapConfigurationPropertySource(map))
            .bind("transittrack.gtfs-rt", GtfsRtProperties::class.java)
            .orElse(null) ?: GtfsRtProperties()

    @Test
    fun `defaults`() {
        val p = bind(emptyMap())
        assertThat(p.enabled).isTrue()
        assertThat(p.cacheTtl).isEqualTo(Duration.ofSeconds(5))
    }

    @Test
    fun `cache ttl binds`() {
        assertThat(bind(mapOf("transittrack.gtfs-rt.cache-ttl" to "10s")).cacheTtl).isEqualTo(Duration.ofSeconds(10))
    }
}
