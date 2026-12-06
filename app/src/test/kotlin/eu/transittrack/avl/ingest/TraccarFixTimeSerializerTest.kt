package eu.transittrack.avl.ingest

import java.time.Instant
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull

import eu.transittrack.ProjectJson

class TraccarFixTimeSerializerTest {
    private fun decode(raw: String): Instant? = ProjectJson.decodeFromString(TraccarFixTimeSerializer, raw)

    @Test
    fun `parses offset with colon`() {
        assertThat(decode("\"2026-12-06T10:15:30.000+00:00\"")).isEqualTo(Instant.parse("2026-12-06T10:15:30Z"))
    }

    @Test
    fun `parses offset without colon`() {
        assertThat(decode("\"2026-12-06T12:15:30.000+0200\"")).isEqualTo(Instant.parse("2026-12-06T10:15:30Z"))
    }

    @Test
    fun `parses zulu`() {
        assertThat(decode("\"2026-12-06T10:15:30Z\"")).isEqualTo(Instant.parse("2026-12-06T10:15:30Z"))
    }

    @Test
    fun `unparseable value decodes to null`() {
        assertThat(decode("\"yesterday\"")).isNull()
    }

    @Test
    fun `value without offset decodes to null`() {
        assertThat(decode("\"2026-12-06T10:15:30\"")).isNull()
    }

    @Test
    fun `encodes as iso instant`() {
        assertThat(ProjectJson.encodeToString(TraccarFixTimeSerializer, Instant.parse("2026-12-06T10:15:30Z")))
            .isEqualTo("\"2026-12-06T10:15:30Z\"")
    }
}
