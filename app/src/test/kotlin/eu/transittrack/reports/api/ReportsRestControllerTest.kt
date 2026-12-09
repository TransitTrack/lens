package eu.transittrack.reports.api

import java.time.LocalDate
import kotlin.test.Test

import org.hamcrest.Matchers.nullValue
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

import eu.transittrack.reports.model.RouteAdherenceSummary
import eu.transittrack.reports.model.StopPassage
import eu.transittrack.reports.read.AdherenceReadService
import eu.transittrack.reports.read.CoverageReadService
import eu.transittrack.rest.generated.model.AvlReportCoverage
import eu.transittrack.rest.generated.model.CoverageDay
import eu.transittrack.rest.generated.model.CoverageRoute
import eu.transittrack.rest.generated.model.CoverageTrip

class ReportsRestControllerTest {
    @Test
    fun `routes report filters and paginates through generated REST interface`() {
        val read = mock<AdherenceReadService>()
        whenever(read.allRoutesAdherence("avl", "2026-01-01", "2026-01-02"))
            .thenReturn(listOf(RouteAdherenceSummary("1", "A", 4, 2.0, 0.5), RouteAdherenceSummary("2", "B", 2, 1.0, 1.0)))
        val mvc = MockMvcBuilders.standaloneSetup(ReportsRestController(read, mock<CoverageReadService>())).build()
        mvc
            .perform(
                get("/api/v1/feeds/avl/avl/reports/route-adherence")
                    .param("startDate", "2026-01-01")
                    .param("endDate", "2026-01-02")
                    .param("offset", "1")
                    .param("limit", "1"),
            ).andExpect(status().isOk)
            .andExpect(header().string("X-Total-Count", "2"))
            .andExpect(jsonPath("$[0].routeId").value("2"))
            .andExpect(jsonPath("$[1]").doesNotExist())
    }

    @Test
    fun `invalid date range returns a problem response`() {
        val mvc = MockMvcBuilders.standaloneSetup(ReportsRestController(mock<AdherenceReadService>(), mock<CoverageReadService>())).build()
        mvc
            .perform(
                get("/api/v1/feeds/avl/avl/reports/route-adherence")
                    .param("startDate", "2026-01-03")
                    .param("endDate", "2026-01-02"),
            ).andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.status").value(400))
    }

    @Test
    fun `stop report maps service dates and nullable observations`() {
        val read = mock<AdherenceReadService>()
        val passage =
            StopPassage("trip", "route", null, LocalDate.of(2026, 1, 1), "stop", null, 2, 100, null, null, "bus", null, null, null)
        whenever(read.stopAdherence("avl", "stop", "2026-01-01", "2026-01-02")).thenReturn(listOf(passage))
        val mvc = MockMvcBuilders.standaloneSetup(ReportsRestController(read, mock<CoverageReadService>())).build()
        mvc
            .perform(
                get("/api/v1/feeds/avl/avl/stops/stop/adherence")
                    .param("startDate", "2026-01-01")
                    .param("endDate", "2026-01-02"),
            ).andExpect(status().isOk)
            .andExpect(jsonPath("$[0].serviceDate").value("2026-01-01"))
            .andExpect(jsonPath("$[0].scheduledSec").value(100))
            .andExpect(header().string("X-Total-Count", "1"))
    }

    @Test
    fun `stop report carries the vehicle label, or null when there is none`() {
        val read = mock<AdherenceReadService>()
        val labelled =
            StopPassage(
                "trip", "route", null, LocalDate.of(2026, 1, 1), "stop", null, 2, 100, null, null, "192",
                "PY4652R(pks194)", null, null,
            )
        val unlabelled = labelled.copy(vehicleId = "193", vehicleLabel = null)
        whenever(read.stopAdherence("avl", "stop", "2026-01-01", "2026-01-02")).thenReturn(listOf(labelled, unlabelled))
        val mvc = MockMvcBuilders.standaloneSetup(ReportsRestController(read, mock<CoverageReadService>())).build()
        mvc
            .perform(
                get("/api/v1/feeds/avl/avl/stops/stop/adherence")
                    .param("startDate", "2026-01-01")
                    .param("endDate", "2026-01-02"),
            ).andExpect(status().isOk)
            .andExpect(jsonPath("$[0].vehicleId").value("192"))
            .andExpect(jsonPath("$[0].vehicleLabel").value("PY4652R(pks194)"))
            .andExpect(jsonPath("$[1].vehicleId").value("193"))
            .andExpect(jsonPath("$[1].vehicleLabel").value(nullValue()))
    }

    @Test
    fun `invalid pagination is rejected`() {
        val mvc = MockMvcBuilders.standaloneSetup(ReportsRestController(mock<AdherenceReadService>(), mock<CoverageReadService>())).build()
        mvc
            .perform(
                get("/api/v1/feeds/avl/avl/reports/route-adherence")
                    .param("startDate", "2026-01-01")
                    .param("endDate", "2026-01-02")
                    .param("limit", "501"),
            ).andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.status").value(400))
    }

    @Test
    fun `coverage endpoint serves the coverage read model`() {
        val coverage = mock<CoverageReadService>()
        whenever(coverage.coverage("avl", "2026-01-01", "2026-01-02", "R1")).thenReturn(
            AvlReportCoverage(
                timeZone = "Europe/Warsaw",
                days = listOf(CoverageDay("2026-01-01", 5L, 2)),
                routes = listOf(CoverageRoute("R1", 5L, 2)),
                trips = listOf(CoverageTrip("T1", 5L)),
            ),
        )
        val mvc = MockMvcBuilders.standaloneSetup(ReportsRestController(mock<AdherenceReadService>(), coverage)).build()
        mvc
            .perform(
                get("/api/v1/feeds/avl/avl/reports/coverage")
                    .param("startDate", "2026-01-01")
                    .param("endDate", "2026-01-02")
                    .param("routeId", "R1"),
            ).andExpect(status().isOk)
            .andExpect(jsonPath("$.timeZone").value("Europe/Warsaw"))
            .andExpect(jsonPath("$.days[0].date").value("2026-01-01"))
            .andExpect(jsonPath("$.routes[0].routeId").value("R1"))
            .andExpect(jsonPath("$.trips[0].tripId").value("T1"))
    }

    @Test
    fun `coverage endpoint rejects an inverted range`() {
        val mvc =
            MockMvcBuilders
                .standaloneSetup(ReportsRestController(mock<AdherenceReadService>(), mock<CoverageReadService>()))
                .build()
        mvc
            .perform(
                get("/api/v1/feeds/avl/avl/reports/coverage")
                    .param("startDate", "2026-01-03")
                    .param("endDate", "2026-01-02"),
            ).andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.status").value(400))
    }
}
