package eu.transittrack.rider

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEqualTo
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

import eu.transittrack.predict.PredictionAlgorithm
import eu.transittrack.predict.model.EarlyError
import eu.transittrack.predict.model.PredictionAccuracyRepository

class RiderMarginsTest {
    /** Measured for STPT over December 2026. */
    private val stpt =
        listOf(60 to -63.0, 180 to -93.0, 300 to -121.0, 600 to -179.0, 900 to -224.0, 1200 to -253.0, 1800 to -296.0)
            .map { (horizon, p10) -> EarlyError(horizon, 5_000, p10) }

    @Test
    fun `margin covers how early vehicles come at that lead time`() {
        val table = MarginTable(stpt)

        assertThat(listOf(45L, 200, 400, 800, 1_700).map(table::marginSec)).isEqualTo(listOf(90, 150, 180, 240, 300))
    }

    @Test
    fun `beyond the last measured lead time its margin still applies`() {
        assertThat(MarginTable(stpt).marginSec(3_000)).isEqualTo(300)
    }

    @Test
    fun `vehicles that never come early need no margin`() {
        assertThat(MarginTable(listOf(EarlyError(300, 5_000, 12.0))).marginSec(200)).isEqualTo(0)
    }

    @Test
    fun `too few samples use the cautious defaults`() {
        val table = MarginTable(listOf(EarlyError(300, 499, -10.0), EarlyError(900, 499, -10.0), EarlyError(1800, 499, -10.0)))

        assertThat(listOf(299L, 899, 900).map(table::marginSec)).isEqualTo(listOf(180, 300, 420))
    }

    @Test
    fun `nothing measured uses the cautious defaults`() {
        assertThat(listOf(0L, 299, 300, 899, 900, 5_000).map(MarginTable(emptyList())::marginSec))
            .isEqualTo(listOf(180, 180, 300, 300, 420, 420))
    }

    @Test
    fun `errors of the last 30 days are read once and reused`() {
        val accuracies = mock<PredictionAccuracyRepository>()
        whenever(accuracies.earlyErrors("stpt", PredictionAlgorithm.KALMAN, Instant.parse("2026-11-29T12:00:00Z"))).thenReturn(stpt)
        val margins = RiderMargins(accuracies, Clock.fixed(Instant.parse("2026-12-29T12:00:00Z"), ZoneOffset.UTC))

        assertThat(margins.of("stpt", PredictionAlgorithm.KALMAN).marginSec(400)).isEqualTo(180)
        margins.of("stpt", PredictionAlgorithm.KALMAN)

        verify(accuracies, times(1)).earlyErrors(eq("stpt"), any(), any())
    }

    @Test
    fun `a failed read falls back to the defaults`() {
        val accuracies = mock<PredictionAccuracyRepository>()
        whenever(accuracies.earlyErrors(any(), any(), any())).thenThrow(IllegalStateException("database away"))

        val table = RiderMargins(accuracies, Clock.systemUTC()).of("stpt", PredictionAlgorithm.KALMAN)

        assertThat(table.marginSec(400)).isEqualTo(300)
    }
}
