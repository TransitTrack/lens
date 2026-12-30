package eu.transittrack.avl.match

import java.time.Duration
import java.time.Instant
import kotlin.math.abs

/** A vehicle's hold on a trip, as of its last report. */
data class TripClaim(
    val vehicleId: String,
    val reportTs: Instant,
    val scheduleAdherenceSec: Int?,
)

/** [vehicleId] passed stop [stopPathIndex], the last or next-to-last of a trip, at [at]: it served that trip to its end. */
data class TripEnd(
    val vehicleId: String,
    val stopPathIndex: Int,
    val at: Instant,
)

/**
 * Per-feed map of trip to the vehicle that currently holds it, so matchers can keep two vehicles
 * from being reported on the same trip when the feed carries no trip descriptors.
 *
 * Every vehicle state that still carries a trip claims it, even one that is `stale` or whose last
 * report failed (`matched = false`): a holder briefly off the map keeps its trip until it is
 * dropped from its state. Only a matched state can take a trip from another vehicle. Freshness is bounded only by `maxAgeSec`, in [holderOf], against the
 * state's `reportTs`; a failed report that kept its trip carries its own `reportTs`, while a vehicle
 * that went silent keeps the `reportTs` of its last report and so stops counting after `maxAgeSec`.
 *
 * A claim says who is on a trip now; [endsOf] says who has already served it to its end, which
 * outlives the claim: the vehicle goes on to its next trip, but nobody has to run this one again.
 *
 * Not thread-safe: built and used within a single batch.
 */
open class TripClaims(
    private val maxAgeSec: Int,
    private val ends: Map<Long, List<TripEnd>> = emptyMap(),
) {
    private val byTrip = HashMap<Long, TripClaim>()
    private val tripByVehicle = HashMap<String, Long>()

    /** Another vehicle's fresh claim on [tripRowId], as seen by [vehicleId] reporting at [at]; null if free. */
    open fun holderOf(
        tripRowId: Long,
        vehicleId: String,
        at: Instant,
    ): TripClaim? {
        val claim = byTrip[tripRowId] ?: return null
        if (claim.vehicleId == vehicleId) return null
        return claim.takeIf { abs(Duration.between(it.reportTs, at).seconds) <= maxAgeSec }
    }

    /** The vehicles that served [tripRowId] to its end by [at]. */
    open fun endsOf(
        tripRowId: Long,
        at: Instant,
    ): List<TripEnd> = ends[tripRowId].orEmpty().filter { it.at <= at }

    /**
     * Applies [state]: a state without a trip releases the vehicle's claim. A matched state claims
     * its trip, replacing any holder (the matcher already decided the takeover). A state that is not
     * matched (its report failed, or it went stale) only keeps a claim: it refreshes its own hold or
     * takes an unclaimed trip, but never replaces another vehicle's claim.
     */
    open fun record(state: VehicleStateView) {
        // Release only if the vehicle still holds its old trip; another vehicle may have taken it over since.
        tripByVehicle.remove(state.vehicleId)?.let { old ->
            if (byTrip[old]?.vehicleId == state.vehicleId) byTrip.remove(old)
        }
        val tripRowId = state.tripRowId ?: return
        if (!state.matched && byTrip[tripRowId] != null) return
        byTrip[tripRowId] = TripClaim(state.vehicleId, state.reportTs, state.scheduleAdherenceSec)
        tripByVehicle[state.vehicleId] = tripRowId
    }

    companion object {
        /** Never blocks anything: the default for callers that have no claims. */
        val NONE: TripClaims =
            object : TripClaims(0) {
                override fun holderOf(
                    tripRowId: Long,
                    vehicleId: String,
                    at: Instant,
                ): TripClaim? = null

                override fun record(state: VehicleStateView) = Unit
            }

        /**
         * Claims seeded from [states]. When several states share a trip, only those within
         * [maxAgeSec] of the newest of them compete, and the one closest to schedule (no adherence
         * last) holds it, so an old state never shadows a fresh holder. [ends] are the trips already
         * served to their end, by trip.
         */
        fun of(
            states: Collection<VehicleStateView>,
            maxAgeSec: Int,
            ends: Map<Long, List<TripEnd>> = emptyMap(),
        ): TripClaims {
            val claims = TripClaims(maxAgeSec, ends)
            states
                .filter { it.tripRowId != null }
                .groupBy { it.tripRowId }
                .values
                .forEach { sharing ->
                    val newest = sharing.maxOf { it.reportTs }
                    sharing
                        .filter { Duration.between(it.reportTs, newest).seconds <= maxAgeSec }
                        .minWith(compareBy(nullsLast()) { it.scheduleAdherenceSec?.let(::abs) })
                        .let(claims::record)
                }
            return claims
        }
    }
}
