package eu.transittrack.avl.match

import java.time.Duration
import java.time.Instant

import org.springframework.stereotype.Component

import eu.transittrack.avl.AvlProperties
import eu.transittrack.geo.Edge
import eu.transittrack.geo.Point

/** Limit projection to reachable route distance when a recent matched position is available. */
internal fun maxReachableAlong(
    prev: VehicleStateView?,
    tripId: Long?,
    at: Instant,
    cfg: AvlProperties.Match,
): Double? {
    if (prev == null || !prev.matched || prev.tripRowId != tripId || prev.distanceAlongTripM == null) return null
    val elapsed = Duration.between(prev.reportTs, at).toMillis() / 1000.0
    if (elapsed <= 0.0 || elapsed > 600.0) return null
    return prev.distanceAlongTripM!! + cfg.progressToleranceM + elapsed * cfg.maxProgressSpeedMps
}

data class SpatialMatch(
    val stopPathIndex: Int,
    val distanceAlongTripM: Double,
    val deviationM: Double,
    val snapped: Point,
    val heading: Double?,
)

/**
 * Projects a raw position onto a trip pattern's shape. Returns `null` when the position is farther
 * than `match.maxDeviationM` from the shape (and no allowable layover stop nearby — see below), or
 * when it lands more than `match.backtrackToleranceM` behind [minAlongM] (the vehicle's previous
 * along-trip distance on this same trip).
 *
 * Layover stop paths (`stop_path.layover_stop`) are exempt from the shape-deviation check — a
 * vehicle is allowed to be off-route during a scheduled layover, e.g. parked at a depot — mirroring
 * transitclock's `SpatialMatcher.withinAllowableDistanceOfLayover`: when the plain shape projection
 * doesn't land close enough to the shape, fall back to the nearest layover stop the vehicle is
 * within an allowable distance of.
 */
@Component
class SpatialMatcher(
    props: AvlProperties,
) {
    private val cfg = props.match

    fun match(
        geom: PatternGeometry,
        report: Point,
        minAlongM: Double?,
        maxAlongM: Double? = null,
    ): SpatialMatch? {
        val line = geom.line
        val from = if (maxAlongM != null) ((minAlongM ?: 0.0) - cfg.backtrackToleranceM).coerceIn(0.0, line.lengthM) else 0.0
        val to = maxAlongM?.coerceIn(0.0, line.lengthM) ?: line.lengthM
        if (to < from) return null
        val projection = if (maxAlongM != null) line.slice(from, to).project(report) else line.project(report)
        val pr = projection.copy(distanceAlong = projection.distanceAlong + from)
        if (minAlongM != null && pr.distanceAlong < minAlongM - cfg.backtrackToleranceM) return null

        if (pr.deviationM > cfg.maxDeviationM) {
            return nearestAllowableLayover(geom, report, minAlongM, maxAlongM)
        }

        val idx = stopPathIndexAt(geom.stopPathCumM, pr.distanceAlong)
        val heading =
            if (line.lengthM < 10.0) {
                null
            } else {
                val a = (pr.distanceAlong - 5.0).coerceIn(0.0, line.lengthM)
                val b = (pr.distanceAlong + 5.0).coerceIn(0.0, line.lengthM)
                Edge(line.pointAt(a), line.pointAt(b)).heading()
            }
        return SpatialMatch(idx, pr.distanceAlong, pr.deviationM, line.pointAt(pr.distanceAlong), heading)
    }

    /**
     * Closest layover stop path the report is within its allowable distance of, or `null` if none.
     * A pattern's first and last stop paths (its termini) allow plain `layoverDistanceM`: a vehicle
     * departing or arriving drives the shape, so one off it near a terminus is parked (e.g. in a
     * depot), not at the stop — and the first stop has no previous stop to measure from anyway. For
     * a mid-pattern layover, allowable = `max(1.5x the distance from the previous stop,
     * layoverDistanceM)`. Heading is irrelevant at a layover — the vehicle is free to roam — so it's
     * left `null`.
     */
    private fun nearestAllowableLayover(
        geom: PatternGeometry,
        report: Point,
        minAlongM: Double?,
        maxAlongM: Double?,
    ): SpatialMatch? {
        var best: SpatialMatch? = null
        var bestDistanceM = Double.MAX_VALUE
        for (i in geom.layoverStop.indices) {
            if (!geom.layoverStop[i]) continue
            val along = if (i + 1 < geom.stopPathCumM.size) geom.stopPathCumM[i + 1] else geom.line.lengthM
            if (minAlongM != null && along < minAlongM - cfg.backtrackToleranceM) continue
            if (maxAlongM != null && along > maxAlongM) continue

            val layoverLoc = geom.endOfPath(i)
            val distanceToLayoverM = report.distance(layoverLoc)
            val allowableM =
                if (i == 0 || i == geom.layoverStop.lastIndex) {
                    cfg.layoverDistanceM
                } else {
                    val distanceBtwnStopsM = layoverLoc.distance(geom.endOfPath(i - 1))
                    maxOf(distanceBtwnStopsM * 1.5, cfg.layoverDistanceM)
                }
            if (distanceToLayoverM < allowableM && distanceToLayoverM < bestDistanceM) {
                bestDistanceM = distanceToLayoverM
                best = SpatialMatch(i, along, distanceToLayoverM, layoverLoc, heading = null)
            }
        }
        return best
    }

    /** Last index whose cumulative start is <= [along]; clamped to `[0, size-1]`. */
    private fun stopPathIndexAt(
        cum: DoubleArray,
        along: Double,
    ): Int {
        var lo = 0
        var hi = cum.size - 1
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cum[mid] <= along) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }
}
