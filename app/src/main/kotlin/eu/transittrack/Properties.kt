package eu.transittrack

import java.time.Duration

import okhttp3.Credentials
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.NestedConfigurationProperty

import eu.transittrack.avl.ingest.AvlFormat
import eu.transittrack.avl.match.AvlAssignmentMode
import eu.transittrack.predict.PredictionAlgorithm

/**
 * Shared outbound HTTP client settings, used for both GTFS feed downloads and AVL feed polling.
 * Defaults are the permissive union of the two former per-module blocks — large enough for a GTFS
 * zip, harmless as a ceiling for a small AVL protobuf.
 */
@ConfigurationProperties("transittrack.http")
data class HttpClientProperties(
    val connectTimeoutMs: Long = 10_000,
    val readTimeoutMs: Long = 60_000,
    val maxSizeBytes: Long = 524_288_000,
    val userAgent: String = "transittrack/0.0.1",
)

@ConfigurationProperties("transittrack.gtfs")
data class GtfsProperties(
    @NestedConfigurationProperty val ingest: Ingest = Ingest(),
    @NestedConfigurationProperty val retention: Retention = Retention(),
    @NestedConfigurationProperty val polling: Polling = Polling(),
    @NestedConfigurationProperty val titleSanitizing: TitleSanitizing = TitleSanitizing(),
) {
    data class Ingest(
        val autoActivate: Boolean = true,
        val strictValidation: Boolean = false,
        val batchSize: Int = 1000,
        val tempDir: String = "",
    )

    data class Retention(
        val keepRevisionsPerFeed: Int = 5,
    )

    data class Polling(
        val enabled: Boolean = false,
        val sweepCron: String = "0 0 * * * *",
    )

    data class TitleSanitizing(
        val enabled: Boolean = false,
        val capitalizeNames: Boolean = false,
        val regexReplaceListFileName: String? = null,
    )
}

/**
 * Single source of truth for feed definitions. Each entry describes a GTFS schedule feed and,
 * optionally, its real-time vehicle-positions companion under [FeedDef.avl]. `GtfsFeedConfigSynchronizer`
 * upserts every entry into `gtfs_feed`; `AvlFeedConfigSynchronizer` upserts the entries that carry an
 * `avl` block into `avl_feed`, linked back to the same feed code.
 */
@ConfigurationProperties("transittrack.feed")
data class FeedsProperties(
    val pruneConfigFeeds: Boolean = false,
    val feeds: List<FeedDef> = emptyList(),
) {
    data class FeedDef(
        val code: String,
        val name: String,
        val description: String? = null,
        val url: String,
        val pollingCron: String? = null,
        val enabled: Boolean = true,
        val autoActivate: Boolean? = null,
        @NestedConfigurationProperty val avl: AvlDef? = null,
    )

    data class AvlDef(
        val url: String,
        val name: String? = null,
        val format: AvlFormat = AvlFormat.GTFS_RT,
        val pollIntervalSec: Int = 30,
        val assignmentMode: AvlAssignmentMode = AvlAssignmentMode.FULL_INFERENCE,
        val enabled: Boolean = true,
        val headers: Map<String, String> = emptyMap(),
        val predictionAlgorithms: List<PredictionAlgorithm> = listOf(PredictionAlgorithm.SCHEDULE_ADHERENCE),
        /**
         * Optional HTTP Basic credentials for the feed (e.g. a Traccar user), sent as an
         * `Authorization` header on every request for it. Set both or neither, and not together with
         * an `Authorization` entry in [headers]. Prefer a `${...}` placeholder for the password.
         */
        val username: String? = null,
        val password: String? = null,
    ) {
        init {
            require((username == null) == (password == null)) {
                "avl feed '$url': username and password must be set together"
            }
            require(username == null || headers.keys.none { it.equals("Authorization", ignoreCase = true) }) {
                "avl feed '$url': set either username/password or an Authorization header, not both"
            }
        }

        /** [headers], plus `Authorization: Basic …` when [username]/[password] are set. */
        fun requestHeaders(): Map<String, String> =
            if (username == null || password == null) {
                headers
            } else {
                headers + ("Authorization" to Credentials.basic(username, password, Charsets.UTF_8))
            }

        override fun toString(): String =
            "AvlDef(url=$url, name=$name, format=$format, pollIntervalSec=$pollIntervalSec, " +
                "assignmentMode=$assignmentMode, enabled=$enabled, headers=${headers.keys}, " +
                "predictionAlgorithms=$predictionAlgorithms, username=$username, password=${password?.let { "***" }})"
    }
}

@ConfigurationProperties("transittrack.schedule")
data class ScheduleProperties(
    val enabled: Boolean = true,
    val layoverThresholdSec: Int = 60,
    val stopProjectionMaxDeviationM: Double = 100.0,
    val tolerateNoScheduleTrips: Boolean = false,
    val inferredBlocks: InferredBlocks = InferredBlocks(),
) {
    /**
     * Tuning for [eu.transittrack.schedule.derive.InferredBlockBuilder], which chains `block_id`-less
     * trips into vehicle blocks.
     *
     * @property maxLayoverSec longest wait at one terminal still treated as the same vehicle; a longer
     *   gap usually means the vehicle went back to the depot.
     * @property sameTerminalRadiusM two different stops this close together (or sharing a
     *   `parent_station`) are one terminal, e.g. separate arrival and departure platforms.
     * @property deadheadSpeedMps straight-line speed used to decide whether a deadhead gap is long
     *   enough to drive between two terminals.
     */
    data class InferredBlocks(
        val enabled: Boolean = true,
        val allowDeadhead: Boolean = false,
        val maxDeadheadGapSec: Int = 1800,
        val maxLayoverSec: Int = 5400,
        val sameTerminalRadiusM: Double = 100.0,
        val deadheadSpeedMps: Double = 5.0,
    )
}

/**
 * Tuning for the AVL match read cache (see [eu.transittrack.avl.match.cache.AvlCaches]). Heap-only
 * Caffeine; one shared cap and TTL across all caches — per-cache tuning can come later if profiling
 * demands it.
 */
@ConfigurationProperties("transittrack.cache")
data class CacheProperties(
    val ttl: Duration = Duration.ofMinutes(60),
    val maxEntries: Long = 20_000,
)
