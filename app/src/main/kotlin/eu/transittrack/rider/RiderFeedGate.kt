package eu.transittrack.rider

import org.springframework.stereotype.Component

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.gtfs.feed.FeedNotFoundException
import eu.transittrack.gtfs.read.RevisionResolver

/** An agency open to riders, on its active timetable. */
data class RiderFeed(
    val code: String,
    val revisionId: Long,
    val minAppVersion: String,
)

/** The only way into the rider API: an agency that isn't listed is not found, whether or not the feed exists. */
@Component
@ConditionalOnRole(Role.API)
class RiderFeedGate(
    private val props: RiderProperties,
    private val resolver: RevisionResolver,
) {
    fun open(feedCode: String): RiderFeed {
        val listed = props.feeds[feedCode] ?: throw FeedNotFoundException(feedCode)
        return RiderFeed(feedCode, resolver.resolve(feedCode, null), listed.minAppVersion)
    }
}
