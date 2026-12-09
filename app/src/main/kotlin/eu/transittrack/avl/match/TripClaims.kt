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

/**
 * Per-feed map of trip to the vehicle that currently holds it, so matchers can keep two vehicles
 * from being reported on the same trip when the feed carries no trip descriptors.
 *
 * Not thread-safe: built and used within a single batch.
 */
open class TripClaims(
    private val maxAgeSec: Int,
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

    /** Applies [state]: a matched, non-stale state with a trip claims it (replacing any holder); any other state releases the vehicle's claim. */
    open fun record(state: VehicleStateView) {
        // Release only if the vehicle still holds its old trip; another vehicle may have taken it over since.
        tripByVehicle.remove(state.vehicleId)?.let { old ->
            if (byTrip[old]?.vehicleId == state.vehicleId) byTrip.remove(old)
        }
        val tripRowId = state.tripRowId
        if (!state.matched || state.stale || tripRowId == null) return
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

        fun of(
            states: Collection<VehicleStateView>,
            maxAgeSec: Int,
        ): TripClaims {
            val claims = TripClaims(maxAgeSec)
            // Closest to schedule is recorded last, so it wins a shared trip.
            states.sortedBy { abs(it.scheduleAdherenceSec ?: Int.MAX_VALUE) }.reversed().forEach(claims::record)
            return claims
        }
    }
}
