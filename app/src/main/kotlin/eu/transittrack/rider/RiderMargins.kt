package eu.transittrack.rider

import java.time.Clock
import java.time.Duration
import kotlin.math.ceil

import com.github.benmanes.caffeine.cache.Caffeine
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.predict.PredictionAlgorithm
import eu.transittrack.predict.model.EarlyError
import eu.transittrack.predict.model.PredictionAccuracyRepository

/** Timetable departures have no measured error; drivers rarely leave this much before the printed time. */
const val TIMETABLE_MARGIN_SEC = 120

/**
 * How long before its predicted time to be at the stop, so that about 9 of 10 vehicles are caught. Measured
 * per lead time; where there is too little to measure, cautious defaults.
 */
class MarginTable(
    errors: List<EarlyError>,
) {
    private val byHorizon = errors.sortedBy { it.horizonSec }

    fun marginSec(leadSec: Long): Int {
        val measured = byHorizon.firstOrNull { it.horizonSec >= leadSec } ?: byHorizon.lastOrNull()
        if (measured == null || measured.sampleCount < MIN_SAMPLES) return defaultSec(leadSec)
        return (ceil(-measured.p10ErrorSec / STEP_SEC) * STEP_SEC).toInt().coerceAtLeast(0)
    }

    private fun defaultSec(leadSec: Long): Int =
        when {
            leadSec < 300 -> 180
            leadSec < 900 -> 300
            else -> 420
        }

    private companion object {
        const val MIN_SAMPLES = 500
        const val STEP_SEC = 30
    }
}

/** Margins per agency and algorithm, from the last 30 days of measured predictions, refreshed daily. */
@Component
@ConditionalOnRole(Role.API)
class RiderMargins(
    private val accuracies: PredictionAccuracyRepository,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private val tables =
        Caffeine
            .newBuilder()
            .refreshAfterWrite(Duration.ofDays(1))
            .build<Pair<String, PredictionAlgorithm>, MarginTable> { (feedCode, algorithm) ->
                MarginTable(accuracies.earlyErrors(feedCode, algorithm, clock.instant().minus(LOOK_BACK)))
            }

    /** Never fails: a margin is an improvement on the answer, not a reason to give none. */
    fun of(
        feedCode: String,
        algorithm: PredictionAlgorithm,
    ): MarginTable =
        try {
            tables.get(feedCode to algorithm)
        } catch (ex: RuntimeException) {
            log.warn("Reading prediction errors of '{}' failed, using default margins", feedCode, ex)
            MarginTable(emptyList())
        }

    private companion object {
        val LOOK_BACK: Duration = Duration.ofDays(30)
    }
}
