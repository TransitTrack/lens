package eu.transittrack.predict.read

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Picks the one prediction that represents a trip when several vehicles predict it at once - the
 * one running it, and one that has it as the next trip of its block (e.g. after a vehicle swap).
 * The vehicle actually on the trip wins; failing that, the prediction based on the newest report.
 */
fun <T> pickTripPredictor(
    candidates: List<T>,
    tripRowId: Long,
    vehicleId: (T) -> String,
    sourceReportTs: (T) -> Instant?,
    currentTripOf: (String) -> Long?,
): T =
    candidates.singleOrNull()
        ?: candidates.firstOrNull { currentTripOf(vehicleId(it)) == tripRowId }
        ?: candidates.maxWith(compareBy({ sourceReportTs(it) }, { vehicleId(it) }))

/**
 * Service date for a row without a persisted one, with the same rule matching uses
 * (`inferServiceDate`): a trip starting late in the evening, seen after midnight, still belongs to
 * the previous service day.
 */
fun inferDisplayServiceDate(
    at: Instant,
    zone: ZoneId,
    tripStartSec: Int?,
): LocalDate {
    val local = at.atZone(zone)
    val secOfDay = local.toLocalTime().toSecondOfDay()
    return if (tripStartSec != null && secOfDay + 14_400 < tripStartSec) local.toLocalDate().minusDays(1) else local.toLocalDate()
}
