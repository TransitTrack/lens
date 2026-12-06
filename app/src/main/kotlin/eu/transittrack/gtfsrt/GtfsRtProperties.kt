package eu.transittrack.gtfsrt

import java.time.Duration

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("transittrack.gtfs-rt")
data class GtfsRtProperties(
    val enabled: Boolean = true,
    val cacheTtl: Duration = Duration.ofSeconds(5),
)
