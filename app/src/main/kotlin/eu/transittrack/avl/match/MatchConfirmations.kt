package eu.transittrack.avl.match

import java.time.Duration
import java.time.Instant

import com.github.benmanes.caffeine.cache.Caffeine
import org.springframework.stereotype.Component

/** Short-lived evidence for inference transitions, shared across batches in this processor. */
@Component
class MatchConfirmations {
    private data class Key(
        val feed: String,
        val vehicle: String,
        val kind: String,
    )

    private data class Evidence(
        val trip: Long,
        val holder: String?,
        val last: Instant,
        val along: Double,
        val count: Int,
    )

    private val evidence = Caffeine
        .newBuilder()
        .maximumSize(50_000)
        .expireAfterAccess(Duration.ofMinutes(10))
        .build<Key, Evidence>()

    @Synchronized
    fun observe(
        report: AvlReportView,
        kind: String,
        tripId: Long,
        holder: String?,
        along: Double,
        required: Int,
        maxGapSec: Int,
        toleranceM: Double,
        maxSpeedMps: Double,
    ): Int {
        val key = Key(report.feedCode, report.vehicleId, kind)
        val prev = evidence.getIfPresent(key)
        // A backdated report must not rewind the evidence or confirm a transition.
        if (prev != null && report.ts < prev.last) return 0
        if (prev != null && report.ts == prev.last && prev.trip == tripId && prev.holder == holder) return prev.count
        val seconds = prev?.let { Duration.between(it.last, report.ts).toMillis() / 1000.0 }
        val valid = prev != null &&
            prev.trip == tripId &&
            prev.holder == holder &&
            seconds != null &&
            seconds > 0 &&
            seconds <= maxGapSec &&
            along >= prev.along - toleranceM &&
            along - prev.along <= toleranceM + seconds * maxSpeedMps
        val count = if (valid) (prev.count + 1).coerceAtMost(required) else 1
        evidence.put(key, Evidence(tripId, holder, report.ts, along, count))
        return count
    }

    fun clear(
        report: AvlReportView,
        kind: String,
    ) {
        evidence.invalidate(Key(report.feedCode, report.vehicleId, kind))
    }
}
