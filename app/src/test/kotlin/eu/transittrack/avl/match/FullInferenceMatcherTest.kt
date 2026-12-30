package eu.transittrack.avl.match

import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNull
import assertk.assertions.isTrue
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary

import eu.transittrack.avl.AvlProperties
import eu.transittrack.avl.ingest.AvlFormat
import eu.transittrack.avl.model.AvlFeed
import eu.transittrack.avl.model.AvlFeedSourceKind
import eu.transittrack.avl.model.AvlReportRow
import eu.transittrack.avl.model.MatchStatus
import eu.transittrack.avl.model.VehicleState
import eu.transittrack.gtfs.download.FeedDownloader
import eu.transittrack.gtfs.feed.FeedInput
import eu.transittrack.gtfs.feed.GtfsFeedService
import eu.transittrack.gtfs.ingest.IngestionService
import eu.transittrack.gtfs.model.Trip
import eu.transittrack.gtfs.model.TripRepository
import eu.transittrack.gtfs.support.FixtureDownloader
import eu.transittrack.support.PostgresPerClassTest
import eu.transittrack.support.copy

@SpringBootTest(classes = [eu.transittrack.Application::class])
@Import(FullInferenceMatcherTest.Stub::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FullInferenceMatcherTest(
    @Autowired val factory: AvlMatchContextFactory,
    @Autowired val feedService: GtfsFeedService,
    @Autowired val ingestion: IngestionService,
    @Autowired val trips: TripRepository,
    @Autowired val matcher: FullInferenceMatcher,
    @Autowired val spatial: SpatialMatcher,
    @Autowired val scorer: MatchScorer,
    @Autowired val props: AvlProperties,
) : PostgresPerClassTest() {
    @TestConfiguration(proxyBeanMethods = false)
    class Stub {
        @Bean
        @Primary
        fun dl(): FeedDownloader = FixtureDownloader("schedule-sample")
    }

    @BeforeAll
    fun ingest() {
        truncateBeforeFixture()
        feedService.register(FeedInput("g", "G", null, "http://x/g.zip", null))
        ingestion.ingestBlocking("g")
    }

    private val avlFeed =
        AvlFeed(
            code = "a",
            name = "A",
            gtfsFeedCode = "g",
            url = "x",
            format = AvlFormat.GTFS_RT,
            pollIntervalSec = 15,
            assignmentMode = AvlAssignmentMode.FULL_INFERENCE,
            enabled = true,
            headers = null,
            source = AvlFeedSourceKind.CONFIG,
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
        )

    private fun report(
        lat: Double,
        lon: Double,
        ts: Instant,
        descRouteId: String? = null,
        vehicleId: String = "v",
    ): AvlReportView =
        AvlReportRow(
            id = 1L,
            feedCode = "f1",
            vehicleId = vehicleId,
            vehicleLabel = null,
            ts = ts,
            lat = lat,
            lon = lon,
            bearing = null,
            speedMps = null,
            odometerM = null,
            descTripId = null,
            descRouteId = descRouteId,
            descDirectionId = null,
            descStartDate = LocalDate.of(2026, 9, 7),
            descStartTimeSec = null,
            descScheduleRelationship = null,
            currentStopSequence = null,
            currentStopId = null,
            currentStatus = null,
            occupancyStatus = null,
            congestionLevel = null,
            matchStatus = MatchStatus.PENDING,
            matchedAt = null,
            createdAt = Instant.EPOCH,
        )

    private fun prevOnTrip(
        tripRowId: Long,
        alongM: Double,
        consecutiveFailures: Int = 0,
        vehicleId: String = "v",
        reportTs: Instant = Instant.EPOCH,
        adherenceSec: Int? = null,
    ): VehicleStateView =
        VehicleState(
            feedCode = "f1",
            vehicleId = vehicleId,
            vehicleLabel = null,
            reportTs = reportTs,
            lat = 0.0,
            lon = 0.0,
            bearing = null,
            speedMps = null,
            occupancyStatus = null,
            matched = true,
            stale = false,
            consecutiveFailures = consecutiveFailures,
            revisionId = null,
            tripRowId = tripRowId,
            blockPk = null,
            tripPatternId = null,
            stopPathIndex = null,
            distanceAlongTripM = alongM,
            scheduleAdherenceSec = adherenceSec,
            snappedLat = null,
            snappedLon = null,
            updatedAt = Instant.EPOCH,
        )

    private fun ts0805() =
        LocalDate
            .of(2026, 9, 7)
            .atTime(8, 5)
            .atZone(factory.open(avlFeed)!!.zone)
            .toInstant()

    @Test
    fun `recent same trip state bounds forward progress while old or different states do not`() {
        val now = ts0805()
        val previous = prevOnTrip(123L, 1_000.0, reportTs = now.minusSeconds(30))
        assertThat(maxReachableAlong(previous, 123L, now, props.match))
            .isEqualTo(1_000.0 + props.match.progressToleranceM + 30 * props.match.maxProgressSpeedMps)
        assertThat(maxReachableAlong(previous, 456L, now, props.match)).isNull()
        assertThat(maxReachableAlong(previous, 123L, now.plusSeconds(601), props.match)).isNull()
    }

    @Test
    fun `on-shape T1 midpoint with no prev matches T1`() {
        val ctx = factory.open(avlFeed)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val geom = ctx.patternGeometry(trip.tripPatternId!!)!!
        val mid = geom.line.pointAt(geom.line.lengthM / 2.0)

        val outcome = matcher.match(report(mid.lat, mid.lon, ts0805()), prev = null, ctx)

        assertThat(outcome).isInstanceOf(MatchOutcome.Matched::class)
        assertThat((outcome as MatchOutcome.Matched).tripRowId).isEqualTo(trip.id)
    }

    @Test
    fun `advancing along T1 stays matched with larger distance`() {
        val ctx = factory.open(avlFeed)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val geom = ctx.patternGeometry(trip.tripPatternId!!)!!
        val len = geom.line.lengthM
        val p = geom.line.pointAt(0.6 * len)

        val outcome = matcher.match(report(p.lat, p.lon, ts0805()), prevOnTrip(trip.id!!, 0.4 * len), ctx)

        assertThat(outcome).isInstanceOf(MatchOutcome.Matched::class)
        val m = outcome as MatchOutcome.Matched
        assertThat(m.tripRowId).isEqualTo(trip.id)
        assertThat(m.distanceAlongTripM > 0.4 * len).isTrue()
    }

    private fun at(
        hour: Int,
        minute: Int,
    ) = LocalDate
        .of(2026, 9, 7)
        .atTime(hour, minute)
        .atZone(factory.open(avlFeed)!!.zone)
        .toInstant()

    @Test
    fun `vehicle still at the first stop long after departure drops the trip it never started`() {
        val ctx = factory.open(avlFeed)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val start = ctx.patternGeometry(trip.tripPatternId!!)!!.line.pointAt(0.0)

        // T1 leaves S1 at 08:00; at 08:15 the vehicle is still standing there.
        val outcome = matcher.match(report(start.lat, start.lon, at(8, 15)), prevOnTrip(trip.id!!, 0.0), ctx)

        assertThat((outcome as? MatchOutcome.Matched)?.tripRowId).isNotEqualTo(trip.id)
    }

    @Test
    fun `vehicle at the first stop shortly after departure keeps the trip`() {
        val ctx = factory.open(avlFeed)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val start = ctx.patternGeometry(trip.tripPatternId!!)!!.line.pointAt(0.0)

        val outcome = matcher.match(report(start.lat, start.lon, at(8, 5)), prevOnTrip(trip.id!!, 0.0), ctx)

        assertThat(outcome).isInstanceOf(MatchOutcome.Matched::class)
        assertThat((outcome as MatchOutcome.Matched).tripRowId).isEqualTo(trip.id)
    }

    @Test
    fun `vehicle that left the first stop late stays on its trip`() {
        val ctx = factory.open(avlFeed)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val geom = ctx.patternGeometry(trip.tripPatternId!!)!!
        val p = geom.line.pointAt(0.3 * geom.line.lengthM)

        val outcome = matcher.match(report(p.lat, p.lon, at(8, 20)), prevOnTrip(trip.id!!, 0.2 * geom.line.lengthM), ctx)

        assertThat(outcome).isInstanceOf(MatchOutcome.Matched::class)
        assertThat((outcome as MatchOutcome.Matched).tripRowId).isEqualTo(trip.id)
    }

    @Test
    fun `vehicle at the first stop well before departure isn't matched to that trip yet`() {
        val ctx = factory.open(avlFeed)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val start = ctx.patternGeometry(trip.tripPatternId!!)!!.line.pointAt(0.0)

        // T1 leaves S1 at 08:00; 15 minutes before is outside the 10-minute lead.
        val outcome = matcher.match(report(start.lat, start.lon, at(7, 45)), prev = null, ctx)

        assertThat((outcome as? MatchOutcome.Matched)?.tripRowId).isNotEqualTo(trip.id)
    }

    @Test
    fun `vehicle at the first stop shortly before departure is matched to that trip`() {
        val ctx = factory.open(avlFeed)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val start = ctx.patternGeometry(trip.tripPatternId!!)!!.line.pointAt(0.0)

        val outcome = matcher.match(report(start.lat, start.lon, at(7, 52)), prev = null, ctx)

        assertThat(outcome).isInstanceOf(MatchOutcome.Matched::class)
        assertThat((outcome as MatchOutcome.Matched).tripRowId).isEqualTo(trip.id)
    }

    @Test
    fun `vehicle still standing at the terminus after the trip ended drops the finished trip`() {
        val ctx = factory.open(avlFeed)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val geom = ctx.patternGeometry(trip.tripPatternId!!)!!
        val end = geom.line.pointAt(geom.line.lengthM)

        // T1 reaches S4 at 08:30; at 08:45 the vehicle already there on T1 is still standing at S4.
        val outcome = matcher.match(report(end.lat, end.lon, at(8, 45)), prevOnTrip(trip.id!!, geom.line.lengthM), ctx)

        assertThat((outcome as? MatchOutcome.Matched)?.tripRowId).isNotEqualTo(trip.id)
    }

    @Test
    fun `vehicle found at the terminus after the trip ended isn't put on the finished trip`() {
        val ctx = factory.open(avlFeed)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val geom = ctx.patternGeometry(trip.tripPatternId!!)!!
        val end = geom.line.pointAt(geom.line.lengthM)

        val outcome = matcher.match(report(end.lat, end.lon, at(8, 45)), prev = null, ctx)

        assertThat((outcome as? MatchOutcome.Matched)?.tripRowId).isNotEqualTo(trip.id)
    }

    @Test
    fun `vehicle arriving late at the terminus still matches its trip`() {
        val ctx = factory.open(avlFeed)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val geom = ctx.patternGeometry(trip.tripPatternId!!)!!
        val end = geom.line.pointAt(geom.line.lengthM)

        // Running T1 15 minutes late: the arrival at S4 itself must still count.
        val outcome = matcher.match(report(end.lat, end.lon, at(8, 45)), prevOnTrip(trip.id!!, 0.9 * geom.line.lengthM), ctx)

        assertThat(outcome).isInstanceOf(MatchOutcome.Matched::class)
        assertThat((outcome as MatchOutcome.Matched).tripRowId).isEqualTo(trip.id)
    }

    @Test
    fun `garbage position with no prev fails`() {
        val ctx = factory.open(avlFeed)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val geom = ctx.patternGeometry(trip.tripPatternId!!)!!
        val mid = geom.line.pointAt(geom.line.lengthM / 2.0)

        assertThat(matcher.match(report(mid.lat + 0.05, mid.lon + 0.05, ts0805()), prev = null, ctx))
            .isEqualTo(MatchOutcome.Failed)
    }

    /**
     * [ctx] plus a copy of T1 on another route ("RB"), running the same pattern and schedule — two
     * routes sharing a corridor. Listed first among the candidates, so it wins a tied score.
     */
    private fun withSharedCorridor(
        ctx: MatchContext,
        t1: Trip,
    ): Pair<MatchContext, Trip> {
        val other = t1.copy(id = 999_001L, tripId = "X1", routeId = "RB", blockId = null)
        val shared =
            object : MatchContext by ctx {
                override fun trip(tripRowId: Long) = if (tripRowId == other.id) other else ctx.trip(tripRowId)

                override fun scheduleOf(tripRowId: Long) = ctx.scheduleOf(if (tripRowId == other.id) t1.id!! else tripRowId)

                override fun blockTripOf(tripRowId: Long) = if (tripRowId == other.id) null else ctx.blockTripOf(tripRowId)

                override fun candidateTrips(serviceIds: Set<String>) = listOf(other) + ctx.candidateTrips(serviceIds)

                override fun candidateTripsForRoute(
                    routeId: String,
                    serviceIds: Set<String>,
                ) = if (routeId == other.routeId) listOf(other) else ctx.candidateTripsForRoute(routeId, serviceIds)
            }
        return shared to other
    }

    private fun matcherReleasingRouteAfter(failures: Int) =
        FullInferenceMatcher(
            spatial,
            scorer,
            props.copy(match = props.match.copy(releaseDescriptorRouteAfterFailures = failures)),
        )

    @Test
    fun `descriptor route keeps a vehicle off another route's trip on a shared corridor`() {
        val base = factory.open(avlFeed)!!
        val t1 = base.trip(trips.findByTripId(base.revisionId, "T1")!!.id!!)!!
        val (ctx, other) = withSharedCorridor(base, t1)
        val geom = ctx.patternGeometry(t1.tripPatternId!!)!!
        val p = geom.line.pointAt(0.5 * geom.line.lengthM)

        // Continuity and hysteresis would keep the vehicle on route RB; its descriptor says RA.
        val outcome = matcher
            .match(report(p.lat, p.lon, ts0805(), descRouteId = "RA"), prevOnTrip(other.id!!, 0.4 * geom.line.lengthM), ctx)

        assertThat(outcome).isInstanceOf(MatchOutcome.Matched::class)
        assertThat((outcome as MatchOutcome.Matched).tripRowId).isEqualTo(t1.id)
    }

    @Test
    fun `report matching no trip of its descriptor route fails instead of taking another route`() {
        val ctx = factory.open(avlFeed)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val geom = ctx.patternGeometry(trip.tripPatternId!!)!!
        val mid = geom.line.pointAt(geom.line.lengthM / 2.0)

        assertThat(
            matcher
                .match(report(mid.lat, mid.lon, ts0805(), descRouteId = "NOPE"), prevOnTrip(trip.id!!, 0.4 * geom.line.lengthM, 4), ctx),
        ).isEqualTo(MatchOutcome.Failed)
    }

    @Test
    fun `descriptor route is released only after the configured number of failures`() {
        val ctx = factory.open(avlFeed)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val geom = ctx.patternGeometry(trip.tripPatternId!!)!!
        val mid = geom.line.pointAt(geom.line.lengthM / 2.0)
        val releasing = matcherReleasingRouteAfter(5)
        val bogusRoute = report(mid.lat, mid.lon, ts0805(), descRouteId = "NOPE")

        assertThat(releasing.match(bogusRoute, prevOnTrip(trip.id!!, 0.4 * geom.line.lengthM, 4), ctx))
            .isEqualTo(MatchOutcome.Failed)

        val released = releasing.match(bogusRoute, prevOnTrip(trip.id!!, 0.4 * geom.line.lengthM, 5), ctx)
        assertThat(released).isInstanceOf(MatchOutcome.Matched::class)
        assertThat((released as MatchOutcome.Matched).tripRowId).isEqualTo(trip.id)
    }

    @Test
    fun `another trip on the previous trip's route and direction beats a tied trip on another route`() {
        val base = factory.open(avlFeed)!!
        val t1 = base.trip(trips.findByTripId(base.revisionId, "T1")!!.id!!)!!
        val t2 = trips.findByTripId(base.revisionId, "T2")!!
        val (ctx, _) = withSharedCorridor(base, t1)
        val geom = ctx.patternGeometry(t1.tripPatternId!!)!!
        val p = geom.line.pointAt(0.5 * geom.line.lengthM)

        // prev ran T2 (route RA, direction 0, its own block) - no longer a candidate at 08:05. T1 and
        // its RB copy tie on everything else; route continuity has to break the tie towards RA.
        val outcome = matcher.match(report(p.lat, p.lon, ts0805()), prevOnTrip(t2.id!!, 0.0), ctx)

        assertThat(outcome).isInstanceOf(MatchOutcome.Matched::class)
        assertThat((outcome as MatchOutcome.Matched).tripRowId).isEqualTo(t1.id)
    }

    private fun matcherWith(match: AvlProperties.Match) = FullInferenceMatcher(spatial, scorer, props.copy(match = match))

    /** [ctx] whose only candidate trips are [trips]. */
    private fun withOnlyCandidates(
        ctx: MatchContext,
        vararg trips: Trip,
    ): MatchContext =
        object : MatchContext by ctx {
            override fun candidateTrips(serviceIds: Set<String>) = trips.toList()

            override fun candidateTripsForRoute(
                routeId: String,
                serviceIds: Set<String>,
            ) = trips.filter { it.routeId == routeId }
        }

    /**
     * T5 is stored with its template run (06:00-06:10) as start/end, which would keep it out of the
     * candidate window at 08:45; it is offered here with its frequency window (06:00-09:00)
     * instead, while its schedule stays the template, so raw adherence at 08:45 is over two hours.
     */
    private fun frequencyT5(ctx: MatchContext): Trip {
        val stored = ctx.trip(trips.findByTripId(ctx.revisionId, "T5")!!.id!!)!!
        return Trip(
            revisionId = stored.revisionId,
            routeId = stored.routeId,
            serviceId = stored.serviceId,
            tripId = stored.tripId,
            tripHeadsign = stored.tripHeadsign,
            tripShortName = stored.tripShortName,
            directionId = stored.directionId,
            blockId = stored.blockId,
            shapeId = stored.shapeId,
            wheelchairAccessible = stored.wheelchairAccessible,
            bikesAllowed = stored.bikesAllowed,
            tripPatternId = stored.tripPatternId,
            startTimeSec = 6 * 3600,
            endTimeSec = 9 * 3600,
            frequencyBased = stored.frequencyBased,
            noSchedule = stored.noSchedule,
        ).also { it.id = stored.id }
    }

    @Test
    fun `trip the vehicle would be far too early for is not offered`() {
        val base = factory.open(avlFeed)!!
        val t1 = base.trip(trips.findByTripId(base.revisionId, "T1")!!.id!!)!!
        val ctx = withOnlyCandidates(base, t1)
        val p = ctx.patternGeometry(t1.tripPatternId!!)!!.let { it.line.pointAt(0.9 * it.line.lengthM) }
        val r = report(p.lat, p.lon, at(7, 52))

        assertThat(matcher.match(r, prev = null, ctx)).isEqualTo(MatchOutcome.Failed)
        val control = matcherWith(props.match.copy(maxEarlySec = Int.MAX_VALUE)).match(r, prev = null, ctx)
        assertThat((control as? MatchOutcome.Matched)?.tripRowId).isEqualTo(t1.id)
    }

    @Test
    fun `trip the vehicle would be far too late for is not offered`() {
        val base = factory.open(avlFeed)!!
        val t1 = base.trip(trips.findByTripId(base.revisionId, "T1")!!.id!!)!!
        val ctx = withOnlyCandidates(base, t1)
        val p = ctx.patternGeometry(t1.tripPatternId!!)!!.let { it.line.pointAt(0.5 * it.line.lengthM) }
        val r = report(p.lat, p.lon, at(8, 35))

        assertThat(matcherWith(props.match.copy(maxLateSec = 600)).match(r, prev = null, ctx)).isEqualTo(MatchOutcome.Failed)
        val control = matcherWith(props.match.copy(maxLateSec = Int.MAX_VALUE)).match(r, prev = null, ctx)
        assertThat((control as? MatchOutcome.Matched)?.tripRowId).isEqualTo(t1.id)
    }

    @Test
    fun `trip within the bounds is still offered`() {
        val ctx = factory.open(avlFeed)!!
        val trip = trips.findByTripId(ctx.revisionId, "T1")!!
        val geom = ctx.patternGeometry(trip.tripPatternId!!)!!
        val p = geom.line.pointAt(0.5 * geom.line.lengthM)

        val outcome = matcher.match(report(p.lat, p.lon, ts0805()), prev = null, ctx)

        assertThat((outcome as? MatchOutcome.Matched)?.tripRowId).isEqualTo(trip.id)
    }

    @Test
    fun `frequency-based trips are exempt from the bounds`() {
        val base = factory.open(avlFeed)!!
        val t5 = frequencyT5(base)
        val ctx = withOnlyCandidates(base, t5)
        val geom = ctx.patternGeometry(t5.tripPatternId!!)!!
        val p = geom.line.pointAt(0.5 * geom.line.lengthM)

        val outcome = matcher.match(report(p.lat, p.lon, at(8, 45)), prev = null, ctx)

        assertThat((outcome as? MatchOutcome.Matched)?.tripRowId).isEqualTo(t5.id)
    }

    /** Claims holding [tripRowId] for [vehicleId], last reported at [ts] with adherence [adh]. */
    private fun claimsOn(
        tripRowId: Long,
        vehicleId: String = "other",
        adh: Int?,
        ts: Instant = ts0805(),
    ): TripClaims = TripClaims.of(listOf(prevOnTrip(tripRowId, 0.0, vehicleId = vehicleId, reportTs = ts, adherenceSec = adh)), 300)

    /** The state [vehicleId] is left in after [outcome] for a report at [ts]: on the matched trip, or unmatched. */
    private fun stateAfter(
        vehicleId: String,
        ts: Instant,
        outcome: MatchOutcome,
    ): VehicleStateView {
        val m = outcome as? MatchOutcome.Matched
        return VehicleState(
            feedCode = "f1",
            vehicleId = vehicleId,
            vehicleLabel = null,
            reportTs = ts,
            lat = 0.0,
            lon = 0.0,
            bearing = null,
            speedMps = null,
            occupancyStatus = null,
            matched = m != null,
            stale = false,
            consecutiveFailures = if (m != null) 0 else 1,
            revisionId = m?.revisionId,
            tripRowId = m?.tripRowId,
            blockPk = m?.blockPk,
            tripPatternId = m?.tripPatternId,
            stopPathIndex = m?.stopPathIndex,
            distanceAlongTripM = m?.distanceAlongTripM,
            scheduleAdherenceSec = m?.scheduleAdherenceSec,
            snappedLat = null,
            snappedLon = null,
            updatedAt = ts,
        )
    }

    /** T1, the only candidate, and a report from "v" at its midpoint at 08:05 (about 10 minutes early). */
    private fun t1MidpointAt0805(): Triple<MatchContext, Trip, AvlReportView> {
        val base = factory.open(avlFeed)!!
        val t1 = base.trip(trips.findByTripId(base.revisionId, "T1")!!.id!!)!!
        val ctx = withOnlyCandidates(base, t1)
        val p = ctx.patternGeometry(t1.tripPatternId!!)!!.let { it.line.pointAt(0.5 * it.line.lengthM) }
        return Triple(ctx, t1, report(p.lat, p.lon, ts0805()))
    }

    private fun MatchOutcome.tripRowId() = (this as? MatchOutcome.Matched)?.tripRowId

    @Test
    fun `trip held by an on-schedule vehicle is not offered`() {
        val (ctx, t1, r) = t1MidpointAt0805()

        assertThat(matcher.match(r, prev = null, ctx, claimsOn(t1.id!!, adh = 0)).tripRowId()).isNotEqualTo(t1.id)
        // Control: without the claim the same report is matched to T1, so the claim is what blocks it.
        assertThat(matcher.match(r, prev = null, ctx, TripClaims.NONE).tripRowId()).isEqualTo(t1.id)
    }

    @Test
    fun `one better observation cannot immediately take over a held trip`() {
        val (ctx, t1, r) = t1MidpointAt0805()

        // About 600 s early against a holder 1800 s late: 600 + 300 <= 1800.
        assertThat(matcher.match(r, prev = null, ctx, claimsOn(t1.id!!, adh = 1_800)).tripRowId()).isNotEqualTo(t1.id)
        // Control: a holder only 800 s late is within the margin (600 + 300 > 800) and keeps the trip.
        assertThat(matcher.match(r, prev = null, ctx, claimsOn(t1.id!!, adh = 800)).tripRowId()).isNotEqualTo(t1.id)
    }

    @Test
    fun `holder without adherence still requires takeover confirmation`() {
        val (ctx, t1, r) = t1MidpointAt0805()

        assertThat(matcher.match(r, prev = null, ctx, claimsOn(t1.id!!, adh = null)).tripRowId()).isNotEqualTo(t1.id)
        // Control: the same holder with adherence does block.
        assertThat(matcher.match(r, prev = null, ctx, claimsOn(t1.id!!, adh = 0)).tripRowId()).isNotEqualTo(t1.id)
    }

    @Test
    fun `takeover requires distinct consecutive observations`() {
        val (ctx, t1, first) = t1MidpointAt0805()
        val candidate = matcherWith(props.match)
        val claims = claimsOn(t1.id!!, adh = 1_800)

        fun observation(seconds: Long) = report(first.lat, first.lon, first.ts.plusSeconds(seconds))
        assertThat(candidate.match(observation(0), null, ctx, claims).tripRowId()).isNotEqualTo(t1.id)
        assertThat(candidate.match(observation(0), null, ctx, claims).tripRowId()).isNotEqualTo(t1.id)
        assertThat(candidate.match(observation(30), null, ctx, claims).tripRowId()).isNotEqualTo(t1.id)
        assertThat(candidate.match(observation(60), null, ctx, claims).tripRowId()).isEqualTo(t1.id)
    }

    @Test
    fun `takeover evidence expires after a reporting gap`() {
        val (ctx, t1, first) = t1MidpointAt0805()
        val candidate = matcherWith(props.match)

        fun observation(seconds: Long) = report(first.lat, first.lon, first.ts.plusSeconds(seconds))

        fun claim(seconds: Long) = claimsOn(t1.id!!, adh = 1_800, ts = first.ts.plusSeconds(seconds))
        assertThat(candidate.match(observation(0), null, ctx, claim(0)).tripRowId()).isNotEqualTo(t1.id)
        assertThat(candidate.match(observation(30), null, ctx, claim(30)).tripRowId()).isNotEqualTo(t1.id)
        assertThat(candidate.match(observation(240), null, ctx, claim(240)).tripRowId()).isNotEqualTo(t1.id)
    }

    @Test
    fun `pending takeover logs the report candidate and holder`() {
        val (ctx, t1, first) = t1MidpointAt0805()
        val candidate = matcherWith(props.match)
        val logger = LoggerFactory.getLogger(FullInferenceMatcher::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            candidate.match(first, null, ctx, claimsOn(t1.id!!, adh = 1_800))
            val message = appender.list.first { it.formattedMessage.contains("rejected=takeover_pending") }.formattedMessage
            assertThat(message).contains("vehicle=v")
            assertThat(message).contains("trip=T1")
            assertThat(message).contains("holder=other")
            assertThat(message).contains("report=1")
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `switch to a different trip requires consecutive observations`() {
        val (ctx, t1, first) = t1MidpointAt0805()
        val candidate = matcherWith(props.match)
        val other = trips.findByTripId(ctx.revisionId, "T3")!!
        val prev = prevOnTrip(other.id!!, 0.0, reportTs = first.ts.minusSeconds(30))

        fun observation(seconds: Long) = report(first.lat, first.lon, first.ts.plusSeconds(seconds))
        assertThat(candidate.match(observation(0), prev, ctx).tripRowId()).isNotEqualTo(t1.id)
        assertThat(candidate.match(observation(30), prev, ctx).tripRowId()).isNotEqualTo(t1.id)
        assertThat(candidate.match(observation(60), prev, ctx).tripRowId()).isEqualTo(t1.id)
    }

    @Test
    fun `handing over to the next trip of the block needs no switch confirmation`() {
        val ctx = factory.open(avlFeed)!!
        val t1 = ctx.trip(trips.findByTripId(ctx.revisionId, "T1")!!.id!!)!!
        val t4 = ctx.trip(trips.findByTripId(ctx.revisionId, "T4")!!.id!!)!!
        val t1Geom = ctx.patternGeometry(t1.tripPatternId!!)!!
        val leaving = ctx.patternGeometry(t4.tripPatternId!!)!!.line.pointAt(10.0)
        val now = at(8, 41)
        // T1 (block B1) ended at S4 at 08:30; the vehicle that ran it now leaves S4 on T4, B1's next trip.
        val prev = prevOnTrip(t1.id!!, t1Geom.line.lengthM, reportTs = now.minusSeconds(30))

        val outcome = matcherWith(props.match).match(report(leaving.lat, leaving.lon, now), prev, ctx)

        assertThat(outcome.tripRowId()).isEqualTo(t4.id)
    }

    /**
     * T1, held by "other" running 1800 s late, plus "A1": a copy of T1 on route RB whose schedule
     * runs 500 s later, so a vehicle at T1's midpoint at 08:05 is about 600 s early for T1 and about
     * 1100 s early for A1. Scored on schedule alone, T1 beats A1 by more than the hysteresis.
     */
    private fun heldTripOutscoringIncumbent(): Triple<MatchContext, Trip, Trip> {
        val base = factory.open(avlFeed)!!
        val t1 = base.trip(trips.findByTripId(base.revisionId, "T1")!!.id!!)!!
        val a1 = t1.copy(id = 999_002L, tripId = "A1", routeId = "RB", blockId = null)
        val ctx =
            object : MatchContext by base {
                override fun trip(tripRowId: Long) = if (tripRowId == a1.id) a1 else base.trip(tripRowId)

                override fun scheduleOf(tripRowId: Long) =
                    if (tripRowId == a1.id) {
                        base.scheduleOf(t1.id!!).map { sp ->
                            sp.copy(arrivalSec = sp.arrivalSec?.plus(500), departureSec = sp.departureSec?.plus(500))
                        }
                    } else {
                        base.scheduleOf(tripRowId)
                    }

                override fun blockTripOf(tripRowId: Long) = if (tripRowId == a1.id) null else base.blockTripOf(tripRowId)

                override fun candidateTrips(serviceIds: Set<String>) = listOf(t1, a1)

                override fun candidateTripsForRoute(
                    routeId: String,
                    serviceIds: Set<String>,
                ) = listOf(t1, a1).filter { it.routeId == routeId }
            }
        return Triple(ctx, t1, a1)
    }

    @Test
    fun `vehicle keeps its incumbent trip while a switch onto a held trip is confirmed`() {
        val (ctx, t1, a1) = heldTripOutscoringIncumbent()
        val match = props.match
            .copy(scoreWeights = AvlProperties.ScoreWeights(deviation = 0.2, heading = 0.0, schedule = 0.8, continuity = 0.0))
        val candidate = FullInferenceMatcher(spatial, MatchScorer(props.copy(match = match)), props.copy(match = match))
        val geom = ctx.patternGeometry(t1.tripPatternId!!)!!
        val p = geom.line.pointAt(0.5 * geom.line.lengthM)
        val start = ts0805()
        var prev = prevOnTrip(a1.id!!, 0.5 * geom.line.lengthM, reportTs = start.minusSeconds(30))

        val assigned =
            listOf(0L, 30L, 60L).map { seconds ->
                val at = start.plusSeconds(seconds)
                val outcome = candidate.match(report(p.lat, p.lon, at), prev, ctx, claimsOn(t1.id!!, adh = 1_800, ts = at))
                prev = stateAfter("v", at, outcome)
                outcome.tripRowId()
            }

        // Switch and takeover are counted on the same reports: no report leaves the vehicle unmatched.
        assertThat(assigned).isEqualTo(listOf(a1.id, a1.id, t1.id))
    }

    @Test
    fun `own claim never blocks`() {
        val (ctx, t1, r) = t1MidpointAt0805()

        assertThat(matcher.match(r, prev = null, ctx, claimsOn(t1.id!!, vehicleId = "v", adh = 0)).tripRowId()).isEqualTo(t1.id)
        // Control: the same claim held by another vehicle does block.
        assertThat(matcher.match(r, prev = null, ctx, claimsOn(t1.id!!, vehicleId = "other", adh = 0)).tripRowId())
            .isNotEqualTo(t1.id)
    }

    @Test
    fun `claim older than claimMaxAgeSec is ignored`() {
        val (ctx, t1, r) = t1MidpointAt0805()
        val stale = ts0805().minusSeconds(600)

        assertThat(matcher.match(r, prev = null, ctx, claimsOn(t1.id!!, adh = 0, ts = stale)).tripRowId()).isEqualTo(t1.id)
        // Control: the same claim within claimMaxAgeSec does block.
        assertThat(matcher.match(r, prev = null, ctx, claimsOn(t1.id!!, adh = 0, ts = ts0805().minusSeconds(240))).tripRowId())
            .isNotEqualTo(t1.id)
    }

    @Test
    fun `claim is released when the holder misses the departure`() {
        val ctx = factory.open(avlFeed)!!
        val t1 = ctx.trip(trips.findByTripId(ctx.revisionId, "T1")!!.id!!)!!
        val geom = ctx.patternGeometry(t1.tripPatternId!!)!!
        val start = geom.line.pointAt(0.0)
        val p = geom.line.pointAt(0.1 * geom.line.lengthM)
        val now = at(8, 15)
        val holderPrev = prevOnTrip(t1.id!!, 0.0, vehicleId = "other", reportTs = now.minusSeconds(30), adherenceSec = 0)
        val challenger = report(p.lat, p.lon, now)
        val unclaimed = matcher.match(challenger, prev = null, ctx, TripClaims.NONE)

        // Before the release the on-schedule holder keeps T1 from the late challenger.
        val claims = TripClaims.of(listOf(holderPrev), props.match.claimMaxAgeSec)
        val held = matcher.match(challenger, prev = null, ctx, claims)
        assertThat(unclaimed.tripRowId()).isEqualTo(t1.id)
        assertThat(held).isNotEqualTo(unclaimed)

        // The holder is still at T1's first stop 15 minutes after departure: it loses T1, and so its claim.
        val holderOutcome = matcher.match(report(start.lat, start.lon, now, vehicleId = "other"), holderPrev, ctx, claims)
        claims.record(stateAfter("other", now, holderOutcome))
        assertThat(claims.holderOf(t1.id!!, "v", now)).isNull()

        assertThat(matcher.match(challenger, prev = null, ctx, claims)).isEqualTo(unclaimed)
    }

    @Test
    fun `frequency-based trips are never blocked by claims`() {
        val base = factory.open(avlFeed)!!
        val t5 = frequencyT5(base)
        val ctx = withOnlyCandidates(base, t5)
        val p = ctx.patternGeometry(t5.tripPatternId!!)!!.let { it.line.pointAt(0.5 * it.line.lengthM) }

        val outcome = matcher.match(report(p.lat, p.lon, at(8, 45)), prev = null, ctx, claimsOn(t5.id!!, adh = 0, ts = at(8, 45)))

        assertThat(outcome.tripRowId()).isEqualTo(t5.id)
    }

    /** [t1] served to its last stop (scheduled 08:30) by [vehicleId], [adh] seconds after schedule. */
    private fun servedBy(
        t1: Trip,
        vehicleId: String,
        adh: Long,
    ) = TripClaims.of(emptyList(), 300, mapOf(t1.id!! to listOf(TripEnd(vehicleId, 3, at(8, 30).plusSeconds(adh)))))

    /** T1, the only candidate, and a report at S3 at 08:45, 25 minutes behind T1's schedule. */
    private fun t1LateAtS3(): Triple<MatchContext, Trip, AvlReportView> {
        val base = factory.open(avlFeed)!!
        val t1 = base.trip(trips.findByTripId(base.revisionId, "T1")!!.id!!)!!
        val p = base.patternGeometry(t1.tripPatternId!!)!!.let { it.line.pointAt(it.stopPathCumM[3]) }
        return Triple(withOnlyCandidates(base, t1), t1, report(p.lat, p.lon, at(8, 45)))
    }

    @Test
    fun `trip another vehicle has served to its end is not offered`() {
        val (ctx, t1, r) = t1LateAtS3()

        assertThat(matcher.match(r, prev = null, ctx, servedBy(t1, "other", adh = 200)).tripRowId()).isNull()
        // Controls: the vehicle that served it, and an end still to come at the time of the report, don't block.
        assertThat(matcher.match(r, prev = null, ctx, servedBy(t1, "v", adh = 200)).tripRowId()).isEqualTo(t1.id)
        assertThat(matcher.match(r, prev = null, ctx, servedBy(t1, "other", adh = 1_000)).tripRowId()).isEqualTo(t1.id)
    }

    @Test
    fun `vehicle already on a trip keeps it after another vehicle has served it`() {
        val (ctx, t1, r) = t1LateAtS3()
        val s3M = ctx.patternGeometry(t1.tripPatternId!!)!!.stopPathCumM[3]
        val prev = prevOnTrip(t1.id!!, s3M - 50.0, reportTs = r.ts.minusSeconds(30))

        assertThat(matcher.match(r, prev, ctx, servedBy(t1, "other", adh = 200)).tripRowId()).isEqualTo(t1.id)
    }

    @Test
    fun `trip a vehicle ended far too early is still offered to one clearly closer to schedule`() {
        val (ctx, t1, _) = t1LateAtS3()
        val p = ctx.patternGeometry(t1.tripPatternId!!)!!.let { it.line.pointAt(it.stopPathCumM[2]) }
        val onTime = report(p.lat, p.lon, at(8, 12))

        // "other" was at T1's last stop at 08:11, 19 minutes early; "v" is at S2 two minutes late.
        assertThat(matcher.match(onTime, prev = null, ctx, servedBy(t1, "other", adh = -1_140)).tripRowId()).isEqualTo(t1.id)
        // Control: an end within the takeover margin of the schedule blocks it.
        assertThat(matcher.match(report(p.lat, p.lon, at(8, 35)), prev = null, ctx, servedBy(t1, "other", adh = 0)).tripRowId()).isNull()
    }
}
