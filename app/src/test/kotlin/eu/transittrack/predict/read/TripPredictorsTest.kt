package eu.transittrack.predict.read

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEqualTo

class TripPredictorsTest {
    private data class Row(
        val v: String,
        val ts: Instant?,
    )

    private val t0 = Instant.parse("2026-12-06T10:00:00Z")
    private val t1 = Instant.parse("2026-12-06T10:05:00Z")

    private fun pick(
        candidates: List<Row>,
        currentTripOf: (String) -> Long? = { null },
    ): Row = pickTripPredictor(candidates, 7L, { it.v }, { it.ts }, currentTripOf)

    @Test
    fun `single candidate wins`() {
        val a = Row("a", t0)
        assertThat(pick(listOf(a))).isEqualTo(a)
    }

    @Test
    fun `vehicle currently on the trip wins over newer report`() {
        val a = Row("a", t0)
        val b = Row("b", t1)
        assertThat(pick(listOf(a, b)) { if (it == "a") 7L else 8L }).isEqualTo(a)
    }

    @Test
    fun `newest report wins when nobody is on the trip`() {
        val a = Row("a", t0)
        val b = Row("b", t1)
        assertThat(pick(listOf(a, b))).isEqualTo(b)
    }

    @Test
    fun `tie on report time breaks by vehicle id`() {
        val a = Row("a", t0)
        val b = Row("b", t0)
        assertThat(pick(listOf(a, b))).isEqualTo(b)
    }

    @Test
    fun `late evening trip seen after midnight belongs to previous day`() {
        val at = Instant.parse("2026-12-06T22:30:00Z") // 2026-12-07T00:30 Europe/Bucharest
        val date = inferDisplayServiceDate(at, ZoneId.of("Europe/Bucharest"), 23 * 3600 + 50 * 60)
        assertThat(date).isEqualTo(LocalDate.of(2026, 12, 6))
    }

    @Test
    fun `morning trip stays on the same day`() {
        val at = Instant.parse("2026-12-07T06:30:00Z") // 08:30 Europe/Bucharest
        val date = inferDisplayServiceDate(at, ZoneId.of("Europe/Bucharest"), 8 * 3600)
        assertThat(date).isEqualTo(LocalDate.of(2026, 12, 7))
    }
}
