package eu.transittrack.gtfsrt

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertFailsWith

import assertk.assertThat
import assertk.assertions.isEqualTo

import eu.transittrack.gtfs.draft.DraftKind
import eu.transittrack.gtfs.revision.GtfsRevision
import eu.transittrack.gtfs.revision.GtfsRevisionStatus

class RevisionGuardTest {
    private fun rev(
        id: Long,
        status: GtfsRevisionStatus,
        kind: DraftKind = DraftKind.IMPORT,
        createdAt: Long,
    ) = GtfsRevision(
        feedId = 1,
        status = status,
        sourceUrl = "u",
        kind = kind,
        createdAt = Instant.ofEpochSecond(createdAt),
        id = id,
    )

    @Test
    fun `active newest import is publishable`() {
        val revs = listOf(rev(2, GtfsRevisionStatus.ACTIVE, createdAt = 200), rev(1, GtfsRevisionStatus.SUPERSEDED, createdAt = 100))
        assertThat(checkPublishable("f", 2, revs)).isEqualTo(2L)
    }

    @Test
    fun `no active revision is unavailable`() {
        assertFailsWith<GtfsRtUnavailableException> {
            checkPublishable("f", null, listOf(rev(1, GtfsRevisionStatus.READY, createdAt = 100)))
        }
    }

    @Test
    fun `active draft is unavailable`() {
        val revs = listOf(
            rev(2, GtfsRevisionStatus.ACTIVE, DraftKind.DRAFT, createdAt = 200),
            rev(1, GtfsRevisionStatus.SUPERSEDED, createdAt = 100),
        )
        assertFailsWith<GtfsRtUnavailableException> { checkPublishable("f", 2, revs) }
    }

    @Test
    fun `older import active while newer import is ready is unavailable`() {
        val revs = listOf(rev(2, GtfsRevisionStatus.READY, createdAt = 200), rev(1, GtfsRevisionStatus.ACTIVE, createdAt = 100))
        assertFailsWith<GtfsRtUnavailableException> { checkPublishable("f", 1, revs) }
    }

    @Test
    fun `newer failed or unchanged import does not block`() {
        val revs = listOf(
            rev(3, GtfsRevisionStatus.FAILED, createdAt = 300),
            rev(2, GtfsRevisionStatus.UNCHANGED, createdAt = 200),
            rev(1, GtfsRevisionStatus.ACTIVE, createdAt = 100),
        )
        assertThat(checkPublishable("f", 1, revs)).isEqualTo(1L)
    }

    @Test
    fun `newer draft does not block`() {
        val revs =
            listOf(rev(2, GtfsRevisionStatus.READY, DraftKind.DRAFT, createdAt = 200), rev(1, GtfsRevisionStatus.ACTIVE, createdAt = 100))
        assertThat(checkPublishable("f", 1, revs)).isEqualTo(1L)
    }

    @Test
    fun `old import reactivated after newer import is unavailable`() {
        val revs = listOf(rev(2, GtfsRevisionStatus.SUPERSEDED, createdAt = 200), rev(1, GtfsRevisionStatus.ACTIVE, createdAt = 100))
        assertFailsWith<GtfsRtUnavailableException> { checkPublishable("f", 1, revs) }
    }
}
