package eu.transittrack.avl

import java.time.Duration
import java.time.temporal.ChronoUnit

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.NestedConfigurationProperty
import org.springframework.boot.convert.DurationUnit

@ConfigurationProperties("transittrack.avl")
data class AvlProperties(
    val enabled: Boolean = false,
    @NestedConfigurationProperty val ingest: Ingest = Ingest(),
    @NestedConfigurationProperty val retention: Retention = Retention(),
    @NestedConfigurationProperty val match: Match = Match(),
    @NestedConfigurationProperty val traccar: Traccar = Traccar(),
) {
    data class Traccar(
        /**
         * How long a Traccar feed's `deviceId -> name` map (from `/api/devices`) is reused before
         * it is reloaded. The device list changes rarely, so it is refreshed independently of — and
         * much less often than — the `/api/positions` poll.
         */
        val deviceRefresh: Duration = Duration.ofMinutes(10),
    )

    data class Ingest(
        /**
         * A decoded report older than this is dropped before dedup/insert rather than processed —
         * guards against a feed occasionally emitting stale/bogus timestamps (observed on the
         * `wroclaw` feed) that would otherwise get matched against the wrong service date/trip.
         */
        @DurationUnit(ChronoUnit.HOURS)
        val maxReportAgeHours: Duration = Duration.ofMinutes(10),
    )

    data class Retention(
        val reportDuration: Duration = Duration.ofHours(336),
        val matchDuration: Duration = Duration.ofHours(336),
        val staleVehicleDuration: Duration = Duration.ofHours(3),
        val sweepCron: String = "0 0 * * * *",
    )

    data class Match(
        val backtrackToleranceM: Double = 30.0,
        val maxDeviationM: Double = 60.0,
        /** Maximum plausible progress along a route, plus allowance for projection/GPS noise. */
        val maxProgressSpeedMps: Double = 45.0,
        val progressToleranceM: Double = 100.0,
        val takeoverConfirmations: Int = 3,
        val switchConfirmations: Int = 3,
        val confirmationMaxGapSec: Int = 180,
        /**
         * Layover stop paths are exempt from [maxDeviationM] — a vehicle is allowed to be off-route
         * during a scheduled layover (e.g. parked at a depot). The exemption isn't unconditional
         * though: the vehicle must be within `max(1.5x the distance from the previous stop, this)`
         * of the layover stop, mirroring transitclock's `SpatialMatcher.withinAllowableDistanceOfLayover`.
         * A trip's first and last stops (its termini) are bounded by this alone: kept small so
         * vehicles parked near a terminus (e.g. in a depot) aren't taken for ones waiting to depart
         * or just arrived.
         */
        val layoverDistanceM: Double = 50.0,
        /**
         * Polling cycles with no usable match for a vehicle before it is considered unmatched
         * (`vehicle_state.matched = false`) and its trip/block assignment is dropped. Until this
         * many consecutive failed cycles, a vehicle that had a live match keeps that assignment,
         * flagged `stale`, so a brief GPS/descriptor outage doesn't drop it off its trip.
         */
        val unmatchAfterFailures: Int = 5,
        /**
         * "Went silent" handling for a matched vehicle that stops sending reports (so the failure
         * counter above never advances). Thresholds are `feed.pollIntervalSec` times the cycle
         * count, floored at [silentUnmatchMinSec]. At [silentStaleCycles] the vehicle is flagged
         * `stale` but keeps its trip/block assignment; at [silentUnmatchCycles] the assignment is
         * dropped and `matched` goes false — the same end-state as [unmatchAfterFailures].
         */
        val silentStaleCycles: Int = 3,
        val silentUnmatchCycles: Int = 5,
        val silentUnmatchMinSec: Int = 60,
        /**
         * How long past a trip's scheduled end a vehicle standing at its terminus still counts as
         * on it. After that, trusted-descriptor matching advances it to the next block trip, and
         * full inference stops offering the finished trip (the arrival itself matches however late).
         */
        val tripEndAdvanceGraceSec: Int = 120,
        /** Full inference only: how long before a trip's scheduled start it becomes a candidate. */
        val candidateLeadSec: Int = 600,
        /** Full inference only: how long after a trip's scheduled end it stays a candidate. */
        val candidateTimeSlackSec: Int = 1_800,
        /**
         * Full inference only: a vehicle still standing at a trip's first stop more than this long
         * after the trip's scheduled departure isn't running it - it's parked or laying over - so
         * that trip is dropped from its candidates. Once it actually leaves, it matches as usual,
         * however late.
         */
        val maxFirstStopLatenessSec: Int = 600,
        /**
         * Full inference, one vehicle per trip: another vehicle's claim on a trip counts only if its
         * last report is within this many seconds of the challenger's report (either direction).
         */
        val claimMaxAgeSec: Int = 300,
        /**
         * Full inference, one vehicle per trip: a challenger takes a held trip only if
         * `abs(challengerAdherence) + takeoverMarginSec <= abs(holderAdherence)`.
         */
        val takeoverMarginSec: Int = 300,
        /**
         * Full inference only: a scheduled trip the vehicle would be more than this many seconds
         * early for (raw adherence below `-maxEarlySec`) is dropped from its candidates.
         * Frequency-based and unscheduled trips are exempt.
         */
        val maxEarlySec: Int = 1_200,
        /**
         * Full inference only: a scheduled trip the vehicle would be more than this many seconds
         * late for (raw adherence above `maxLateSec`) is dropped from its candidates.
         * Frequency-based and unscheduled trips are exempt.
         */
        val maxLateSec: Int = 3_600,
        val matchIntervalMs: Long = 5_000,
        val claimBatchSize: Int = 500,
        val reassignHysteresis: Double = 0.15,
        /**
         * A report's descriptor route (`descRouteId`) is always honoured: full inference only
         * considers that route's trips, and a report matching none of them fails (the vehicle keeps
         * its last assignment, flagged `stale`) rather than landing on another route that shares the
         * street. Set this to let full inference consider every route once a vehicle has failed this
         * many consecutive times, for feeds whose route ids are known to be unreliable. `null` (the
         * default) never releases the descriptor route.
         */
        val releaseDescriptorRouteAfterFailures: Int? = null,
        @NestedConfigurationProperty val scoreWeights: ScoreWeights = ScoreWeights(),
    )

    data class ScoreWeights(
        val deviation: Double = 0.4,
        val heading: Double = 0.2,
        val schedule: Double = 0.2,
        val continuity: Double = 0.2,
    )
}
