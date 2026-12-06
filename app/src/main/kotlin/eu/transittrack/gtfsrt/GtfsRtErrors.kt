package eu.transittrack.gtfsrt

import eu.transittrack.gtfs.draft.DraftKind
import eu.transittrack.gtfs.revision.GtfsRevision
import eu.transittrack.gtfs.revision.GtfsRevisionStatus

/** The AVL feed is unknown or disabled, or it has no GTFS feed. */
class GtfsRtFeedNotFoundException(
    message: String,
) : RuntimeException(message)

/** The feed exists but cannot be published right now (e.g. the active GTFS revision is not the newest import). */
class GtfsRtUnavailableException(
    message: String,
) : RuntimeException(message)

/** Loads the data a GTFS-Realtime feed is built from. */
interface GtfsRtSnapshotSource {
    fun load(feedCode: String): GtfsRtSnapshot
}

private val CANDIDATE_STATUSES = setOf(GtfsRevisionStatus.READY, GtfsRevisionStatus.ACTIVE, GtfsRevisionStatus.SUPERSEDED)

/**
 * Returns the active revision id, or throws [GtfsRtUnavailableException] unless the active revision is an import and the newest
 * import that is ready, active or superseded. [revisionsNewestFirst] is `GtfsRevisionRepository.findByFeedNewestFirst(feedId)`.
 */
fun checkPublishable(
    feedCode: String,
    activeRevisionId: Long?,
    revisionsNewestFirst: List<GtfsRevision>,
): Long {
    val active = activeRevisionId?.let { id -> revisionsNewestFirst.firstOrNull { it.id == id } }
        ?: throw GtfsRtUnavailableException("Feed '$feedCode' has no active GTFS revision")
    if (active.kind != DraftKind.IMPORT) {
        throw GtfsRtUnavailableException("Feed '$feedCode' active GTFS revision is not an import")
    }
    val newest = revisionsNewestFirst
        .filter { it.kind == DraftKind.IMPORT && it.status in CANDIDATE_STATUSES }
        .maxByOrNull { it.createdAt }
    if (newest?.id != active.id) {
        throw GtfsRtUnavailableException("Feed '$feedCode' has a newer GTFS import that is not active yet")
    }
    return active.id!!
}
