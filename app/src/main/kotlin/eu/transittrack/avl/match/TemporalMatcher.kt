package eu.transittrack.avl.match

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

/**
 * Schedule adherence: interpolate the scheduled service-day clock at the vehicle's along-trip
 * distance from the trip's ordered [SchedulePoint]s and the per-pattern cumulative stop-path
 * distances, then subtract from the actual service-day seconds. Negative = early.
 */
object TemporalMatcher {
    const val MAX_ABS_ADHERENCE_SEC = 7_200

    fun toServiceSeconds(
        ts: Instant,
        zone: ZoneId,
        serviceDate: LocalDate,
    ): Int = Duration.between(serviceDayStart(serviceDate, zone), ts).seconds.toInt()

    fun adherenceSec(
        schedule: List<SchedulePoint>,
        stopPathCumM: DoubleArray,
        distanceAlongTripM: Double,
        actualServiceSec: Int,
        noSchedule: Boolean,
        patternLengthM: Double,
    ): Int? =
        rawAdherenceSec(schedule, stopPathCumM, distanceAlongTripM, actualServiceSec, noSchedule, patternLengthM)
            ?.takeIf { abs(it) <= MAX_ABS_ADHERENCE_SEC }

    /** [adherenceSec] without the [MAX_ABS_ADHERENCE_SEC] clamp: the true offset, however large. */
    fun rawAdherenceSec(
        schedule: List<SchedulePoint>,
        stopPathCumM: DoubleArray,
        distanceAlongTripM: Double,
        actualServiceSec: Int,
        noSchedule: Boolean,
        patternLengthM: Double,
    ): Int? {
        if (noSchedule || schedule.size < 2) return null
        val n = minOf(schedule.size, stopPathCumM.size)
        if (n < 2) return null

        var i = 0
        while (i < n - 1 && stopPathCumM[i + 1] <= distanceAlongTripM) i++
        val segFrom = stopPathCumM[i]
        val segTo = stopPathCumM.getOrNull(i + 1) ?: patternLengthM
        val frac =
            if (segTo <= segFrom) {
                0.0
            } else {
                ((distanceAlongTripM - segFrom) / (segTo - segFrom)).coerceIn(0.0, 1.0)
            }

        // schedule[k] records the time AT the stop that stop_path k ENDS at (location
        // stopPathCumM[k+1]), not where it begins - see PatternBuild.kt/SchedTripProcessor.kt. So
        // segment [stopPathCumM[i], stopPathCumM[i+1]] is bounded by the PREVIOUS stop's departure
        // (schedule[i-1], located at stopPathCumM[i]) and this segment's own arrival (schedule[i],
        // located at stopPathCumM[i+1]). There's no schedule[-1]: segment 0 is always the degenerate,
        // zero-length path ending at the trip's own first stop, so it just uses schedule[0] for both.
        val fromPoint = if (i == 0) schedule[0] else schedule[i - 1]
        val from = (fromPoint.departureSec ?: fromPoint.arrivalSec) ?: return null
        val to = (schedule[i].arrivalSec ?: schedule[i].departureSec) ?: return null
        val scheduledSec = from + frac * (to - from)

        return (actualServiceSec - scheduledSec).toInt()
    }
}
