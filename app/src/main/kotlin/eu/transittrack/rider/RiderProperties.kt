package eu.transittrack.rider

import java.time.Duration

import org.springframework.boot.context.properties.ConfigurationProperties

/** The public rider API (`/rider/v1`). */
@ConfigurationProperties("transittrack.rider")
data class RiderProperties(
    /** Agencies riders may read, by feed code. A feed that isn't listed answers 404, so adding one for dispatchers doesn't publish it. */
    val feeds: Map<String, Feed> = emptyMap(),
    /** How long the live data of an agency is reused between requests. */
    val liveCacheTtl: Duration = Duration.ofSeconds(5),
) {
    data class Feed(
        /** Oldest installed app version that still works with this API. */
        val minAppVersion: String = "1.0.0",
    )
}
