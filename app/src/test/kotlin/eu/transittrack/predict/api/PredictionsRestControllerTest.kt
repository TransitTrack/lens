package eu.transittrack.predict.api

import kotlin.test.Test

import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

import eu.transittrack.predict.read.HeadwayReadService
import eu.transittrack.predict.read.PredictionReadService
import eu.transittrack.predict.read.PredictionReplayService
import eu.transittrack.rest.generated.model.Headway
import eu.transittrack.rest.generated.model.StopPrediction

class PredictionsRestControllerTest {
    @Test
    fun `vehicle predictions are paginated and scoped to the vehicle`() {
        val read = mock<PredictionReadService>()
        val p = StopPrediction(stopPathIndex = 1, stopId = "s", predictedArrival = "2026-01-01T00:00:00Z")
        val second = p.copy(stopPathIndex = 2)
        whenever(read.vehiclePredictions("avl", "bus", null)).thenReturn(listOf(p, second))
        val mvc = MockMvcBuilders
            .standaloneSetup(
                PredictionsRestController(read, mock<HeadwayReadService>(), mock<PredictionReplayService>()),
            ).build()
        mvc
            .perform(get("/api/v1/feeds/avl/avl/vehicles/bus/predictions").param("offset", "1").param("limit", "1"))
            .andExpect(status().isOk)
            .andExpect(header().string("X-Total-Count", "2"))
            .andExpect(jsonPath("$[0].stopPathIndex").value(2))
            .andExpect(jsonPath("$[1]").doesNotExist())
    }

    @Test
    fun `headway passes route and direction to the service`() {
        val headways = mock<HeadwayReadService>()
        whenever(headways.headway("avl", "s", "r", 1, null)).thenReturn(Headway("s", "r", listOf(120), 1, 60, 180))
        val mvc = MockMvcBuilders
            .standaloneSetup(
                PredictionsRestController(mock<PredictionReadService>(), headways, mock<PredictionReplayService>()),
            ).build()
        mvc
            .perform(get("/api/v1/feeds/avl/avl/stops/s/headway").param("routeId", "r").param("directionId", "1"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.waitSec").value(60))
            .andExpect(jsonPath("$.gapsSec[0]").value(120))
    }

    @Test
    fun `invalid accuracy window is rejected`() {
        val mvc = MockMvcBuilders
            .standaloneSetup(
                PredictionsRestController(mock<PredictionReadService>(), mock<HeadwayReadService>(), mock<PredictionReplayService>()),
            ).build()
        mvc
            .perform(get("/api/v1/feeds/avl/avl/prediction-accuracy").param("sinceDays", "0"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.status").value(400))
    }

    @Test
    fun `accuracy date range must be complete, well formed and ordered`() {
        val mvc =
            MockMvcBuilders
                .standaloneSetup(
                    PredictionsRestController(mock<PredictionReadService>(), mock<HeadwayReadService>(), mock<PredictionReplayService>()),
                ).build()
        val url = "/api/v1/feeds/avl/avl/prediction-accuracy"
        mvc.perform(get(url).param("startDate", "2026-09-06")).andExpect(status().isBadRequest)
        mvc.perform(get(url).param("startDate", "06.09.2026").param("endDate", "2026-09-07")).andExpect(status().isBadRequest)
        mvc.perform(get(url).param("startDate", "2026-09-07").param("endDate", "2026-09-06")).andExpect(status().isBadRequest)
    }

    @Test
    fun `accuracy date range is passed through as an inclusive range`() {
        val read = mock<PredictionReadService>()
        val mvc = MockMvcBuilders
            .standaloneSetup(PredictionsRestController(read, mock<HeadwayReadService>(), mock<PredictionReplayService>()))
            .build()

        mvc
            .perform(
                get("/api/v1/feeds/avl/avl/prediction-accuracy").param("startDate", "2026-09-06").param("endDate", "2026-09-07"),
            ).andExpect(status().isOk)

        verify(read).predictionAccuracy(
            "avl", null, 7, null, null, null, null,
            java.time.LocalDate.of(2026, 9, 6)..java.time.LocalDate.of(2026, 9, 7),
        )
    }

    @Test
    fun `trip replay without scored predictions is not found and a bad date is rejected`() {
        val replays = mock<PredictionReplayService>()
        whenever(replays.tripReplay("avl", "T1", java.time.LocalDate.of(2026, 9, 7))).thenReturn(null)
        val mvc =
            MockMvcBuilders
                .standaloneSetup(PredictionsRestController(mock<PredictionReadService>(), mock<HeadwayReadService>(), replays))
                .build()
        val url = "/api/v1/feeds/avl/avl/prediction-accuracy/trips"

        mvc.perform(get("$url/T1").param("serviceDate", "2026-09-07")).andExpect(status().isNotFound)
        mvc.perform(get("$url/T1").param("serviceDate", "7.9.2026")).andExpect(status().isBadRequest)
        mvc.perform(get(url).param("routeId", "RA").param("serviceDate", "nope")).andExpect(status().isBadRequest)
    }

    @Test
    fun `trip accuracy list is paged`() {
        val replays = mock<PredictionReplayService>()
        whenever(replays.tripAccuracy("avl", "RA", java.time.LocalDate.of(2026, 9, 7))).thenReturn(
            listOf("T1", "T2", "T3").map {
                eu.transittrack.rest.generated.model.TripPredictionAccuracy(
                    tripId = it, routeId = "RA", vehicleIds = listOf("bus"), stopCount = 1, byAlgorithm = emptyList(),
                )
            },
        )
        val mvc =
            MockMvcBuilders
                .standaloneSetup(PredictionsRestController(mock<PredictionReadService>(), mock<HeadwayReadService>(), replays))
                .build()

        mvc
            .perform(
                get("/api/v1/feeds/avl/avl/prediction-accuracy/trips")
                    .param("routeId", "RA")
                    .param("serviceDate", "2026-09-07")
                    .param("offset", "1")
                    .param("limit", "1"),
            ).andExpect(status().isOk)
            .andExpect(header().string("X-Total-Count", "3"))
            .andExpect(jsonPath("$[0].tripId").value("T2"))
    }
}
