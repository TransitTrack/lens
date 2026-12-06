package eu.transittrack.gtfsrt

import java.time.Clock
import java.time.Duration

import com.github.benmanes.caffeine.cache.Caffeine
import com.google.transit.realtime.GtfsRealtime
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Service

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.predict.PredictProperties

enum class GtfsRtKind { TRIP_UPDATES, VEHICLE_POSITIONS }

@Service
@ConditionalOnRole(Role.API)
@ConditionalOnExpression("\${transittrack.avl.enabled:false} and \${transittrack.gtfs-rt.enabled:true}")
class GtfsRtFeedService(
    private val source: GtfsRtSnapshotSource,
    props: GtfsRtProperties,
    predictProps: PredictProperties,
    private val clock: Clock,
) {
    private val maxSourceAge = Duration.ofSeconds(predictProps.run.maxSourceAgeSec.toLong())

    // Caffeine does not store anything when the loader throws, so errors are never cached.
    private val cache = Caffeine
        .newBuilder()
        .expireAfterWrite(props.cacheTtl)
        .build<Pair<String, GtfsRtKind>, ByteArray> { (feedCode, kind) -> message(feedCode, kind).toByteArray() }

    fun message(
        feedCode: String,
        kind: GtfsRtKind,
    ): GtfsRealtime.FeedMessage {
        val snapshot = source.load(feedCode)
        val now = clock.instant()
        return when (kind) {
            GtfsRtKind.TRIP_UPDATES -> TripUpdatesBuilder.build(snapshot, now, maxSourceAge)
            GtfsRtKind.VEHICLE_POSITIONS -> VehiclePositionsBuilder.build(snapshot, now, maxSourceAge)
        }
    }

    fun bytes(
        feedCode: String,
        kind: GtfsRtKind,
    ): ByteArray = cache.get(feedCode to kind)
}
