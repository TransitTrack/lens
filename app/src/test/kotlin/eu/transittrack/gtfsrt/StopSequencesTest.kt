package eu.transittrack.gtfsrt

import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEqualTo

class StopSequencesTest {
    @Test
    fun `linear route maps by stop id`() {
        val result =
            stopSequencesByStopPath(
                listOf(0 to "A", 1 to "B", 2 to "C"),
                listOf(1 to "A", 2 to "B", 3 to "C"),
            )
        assertThat(result).isEqualTo(mapOf(0 to 1, 1 to 2, 2 to 3))
    }

    @Test
    fun `loop route maps each visit to its own sequence`() {
        val result =
            stopSequencesByStopPath(
                listOf(0 to "A", 1 to "B", 2 to "A"),
                listOf(1 to "A", 2 to "B", 5 to "A"),
            )
        assertThat(result).isEqualTo(mapOf(0 to 1, 1 to 2, 2 to 5))
    }

    @Test
    fun `extra stop times are ignored`() {
        val result =
            stopSequencesByStopPath(
                listOf(0 to "A", 1 to "B"),
                listOf(1 to "A", 2 to "X", 3 to "B"),
            )
        assertThat(result).isEqualTo(mapOf(0 to 1, 1 to 3))
    }

    @Test
    fun `unmatched path is absent`() {
        val result =
            stopSequencesByStopPath(
                listOf(0 to "A", 1 to "Z", 2 to "B"),
                listOf(1 to "A", 2 to "B"),
            )
        assertThat(result).isEqualTo(mapOf(0 to 1, 2 to 2))
    }
}
