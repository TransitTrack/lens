package eu.transittrack.avl.read

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEqualTo
import org.mockito.kotlin.mock
import org.springframework.beans.factory.annotation.Autowired

import eu.transittrack.avl.ingest.AvlFormat
import eu.transittrack.avl.match.AvlAssignmentMode
import eu.transittrack.avl.match.AvlMatchContextFactory
import eu.transittrack.avl.model.AvlFeed
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.avl.model.AvlFeedSourceKind
import eu.transittrack.avl.model.AvlReportRow
import eu.transittrack.avl.model.AvlReportRowRepository
import eu.transittrack.avl.model.MatchStatus
import eu.transittrack.avl.model.VehicleMatch
import eu.transittrack.avl.model.VehicleMatchRepository
import eu.transittrack.avl.model.VehicleStateRepository
import eu.transittrack.gtfs.support.PostgresSliceTest
import eu.transittrack.support.PostgresPerMethodTest
import eu.transittrack.util.paging.PageRequest

@PostgresSliceTest
class AvlReadServiceTest(
    @Autowired val feeds: AvlFeedRepository,
    @Autowired val reports: AvlReportRowRepository,
    @Autowired val states: VehicleStateRepository,
    @Autowired val matches: VehicleMatchRepository,
) : PostgresPerMethodTest() {
    // No active revision behind the mock, so the report page resolves times in the system zone.
    private val service by lazy { AvlReadService(feeds, states, reports, matches, mock<AvlMatchContextFactory>(), mock(), mock()) }
    private val zone = ZoneId.systemDefault()
    private val day = LocalDate.parse("2026-09-04")

    private fun saveFeed() =
        feeds.save(
            AvlFeed(
                code = "f", name = "F", gtfsFeedCode = "g", url = "http://x", format = AvlFormat.GTFS_RT,
                pollIntervalSec = 15, assignmentMode = AvlAssignmentMode.FULL_INFERENCE, enabled = true, headers = null,
                source = AvlFeedSourceKind.CONFIG, createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
            ),
        )

    private fun report(
        ts: Instant,
        vehicleId: String = "v",
        lat: Double = 44.0,
        speedMps: Double? = null,
        matchStatus: MatchStatus = MatchStatus.PENDING,
    ) = AvlReportRow(
        feedCode = "f", vehicleId = vehicleId, vehicleLabel = null, ts = ts, lat = lat, lon = 26.0, bearing = null,
        speedMps = speedMps, odometerM = null, descTripId = null, descRouteId = null, descDirectionId = null,
        descStartDate = null, descStartTimeSec = null, descScheduleRelationship = null, currentStopSequence = null,
        currentStopId = null, currentStatus = null, occupancyStatus = null, congestionLevel = null,
        matchStatus = matchStatus, matchedAt = null, createdAt = ts,
    )

    /**
     * Page 2 of 10 (0-based `PageRequest(1, 10)`) over 25 reports is reports 11-20 in ascending `ts`
     * order, with the total counting all 25 — as Spring Data's `Page` did.
     */
    @Test
    fun pagingMatchesPreviousSemantics() {
        saveFeed()
        val base = day.atTime(10, 0).atZone(zone).toInstant()
        // Saved out of order so the result's order comes from the query, not insertion.
        val all = (0 until 25).map { base.plusSeconds(10L * it) }
        all.shuffled(kotlin.random.Random(7)).forEach { reports.save(report(it)) }
        val from = day.atTime(LocalTime.parse("09:00")).atZone(zone).toInstant()
        val until = day.atTime(LocalTime.parse("11:00")).atZone(zone).toInstant()

        val page = reports.findReportPage("f", "v", from, until, PageRequest(1, 10))

        assertThat(page.items.map { it.ts }).isEqualTo(all.subList(10, 20))
        assertThat(page.total).isEqualTo(25L)

        val dto = service.avlReportPage("f", "v", day.toString(), "09:00", "11:00", page = 2, pageSize = 10)

        assertThat(dto.items.map { it.ts }).isEqualTo(page.items.map { it.ts.toString() })
        assertThat(dto.items.mapNotNull { it.match }).isEqualTo(emptyList())
        assertThat(dto.totalCount).isEqualTo(25)
        assertThat(dto.page).isEqualTo(2)
        assertThat(dto.pageSize).isEqualTo(10)

        val last = reports.findReportPage("f", "v", from, until, PageRequest(2, 10))
        assertThat(last.items.map { it.ts }).isEqualTo(all.subList(20, 25))
        assertThat(last.total).isEqualTo(25L)
        assertThat(reports.findReportPage("f", "v", from, until, PageRequest(3, 10)).total).isEqualTo(25L)
    }

    @Test
    fun reportPageKeepsGpsPositionWhenMatchedTripWasRemoved() {
        saveFeed()
        val ts = day.atTime(10, 0).atZone(zone).toInstant()
        val row = reports.save(report(ts, matchStatus = MatchStatus.MATCHED))
        matches.save(
            VehicleMatch(
                avlReportId = row.id!!, feedCode = "f", vehicleId = "v", ts = ts,
                revisionId = 42, tripRowId = 4336313501, blockPk = null, tripPatternId = null,
                stopPathIndex = 0, distanceAlongTripM = 12.0, deviationM = 3.0,
                scheduleAdherenceSec = null, snappedLat = 44.0, snappedLon = 26.0,
                heading = null, score = null, createdAt = ts,
            ),
        )

        val page = service.avlReportPage("f", "v", day.toString(), "09:00", "11:00", 1, 10)

        assertThat(page.totalCount).isEqualTo(1)
        assertThat(page.items.single().ts).isEqualTo(ts.toString())
        assertThat(
            page.items
                .single()
                .matchStatus.name,
        ).isEqualTo("MATCHED")
        assertThat(page.items.single().match).isEqualTo(null)
    }

    /**
     * The track is the vehicle's own positions inside the agency-local window, oldest first, each with its
     * speed and match status; reports of other vehicles and outside the window are left out.
     */
    @Test
    fun vehicleTrackIsTheWindowsPositionsOldestFirst() {
        saveFeed()
        val base = day.atTime(10, 0).atZone(zone).toInstant()
        val inWindow = (0 until 5).map { base.plusSeconds(30L * it) }
        inWindow.reversed().forEachIndexed { i, ts ->
            reports.save(
                report(
                    ts, lat = 44.0 + i, speedMps = 5.0,
                    matchStatus = if (i % 2 ==
                        0
                    ) {
                        MatchStatus.MATCHED
                    } else {
                        MatchStatus.UNMATCHED
                    },
                ),
            )
        }
        reports.save(report(day.atTime(8, 0).atZone(zone).toInstant()))
        reports.save(report(day.atTime(12, 0).atZone(zone).toInstant()))
        reports.save(report(base.plusSeconds(15), vehicleId = "other"))

        val track = service.vehicleTrack("f", "v", day.toString(), "09:00", "11:00")

        assertThat(track.points.map { it.ts }).isEqualTo(inWindow.map { it.toString() })
        // saved newest first, so the oldest got the highest latitude
        assertThat(track.points.map { it.lat }).isEqualTo(listOf(48.0, 47.0, 46.0, 45.0, 44.0))
        assertThat(track.points.map { it.speedMps }).isEqualTo(List(5) { 5.0 })
        assertThat(track.points.map { it.matchStatus.name }).isEqualTo(
            listOf("MATCHED", "UNMATCHED", "MATCHED", "UNMATCHED", "MATCHED"),
        )
        assertThat(track.truncated).isEqualTo(false)
    }
}
