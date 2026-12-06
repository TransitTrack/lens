package eu.transittrack.gtfsrt

import kotlin.test.Test

import com.google.transit.realtime.GtfsRealtime
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

class GtfsRtControllerTest {
    private val service = mock<GtfsRtFeedService>()
    private val mvc = MockMvcBuilders.standaloneSetup(GtfsRtController(service)).build()
    private val message = GtfsRealtime.FeedMessage
        .newBuilder()
        .setHeader(GtfsRealtime.FeedHeader.newBuilder().setGtfsRealtimeVersion("2.0"))
        .build()

    @Test
    fun `trip updates are protobuf`() {
        whenever(service.bytes("f", GtfsRtKind.TRIP_UPDATES)).thenReturn(message.toByteArray())
        mvc
            .perform(get("/gtfs-rt/f/trip-updates"))
            .andExpect(status().isOk)
            .andExpect(content().contentType("application/x-protobuf"))
            .andExpect(content().bytes(message.toByteArray()))
    }

    @Test
    fun `vehicle positions are protobuf`() {
        whenever(service.bytes("f", GtfsRtKind.VEHICLE_POSITIONS)).thenReturn(message.toByteArray())
        mvc
            .perform(get("/gtfs-rt/f/vehicle-positions"))
            .andExpect(status().isOk)
            .andExpect(content().contentType("application/x-protobuf"))
            .andExpect(content().bytes(message.toByteArray()))
    }

    @Test
    fun `debug returns text format`() {
        whenever(service.message("f", GtfsRtKind.TRIP_UPDATES)).thenReturn(message)
        mvc
            .perform(get("/gtfs-rt/f/trip-updates").param("debug", "true"))
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith("text/plain"))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("gtfs_realtime_version: \"2.0\"")))
        verify(service).message("f", GtfsRtKind.TRIP_UPDATES)
    }

    @Test
    fun `unknown feed is 404 problem`() {
        whenever(service.bytes("x", GtfsRtKind.TRIP_UPDATES)).thenThrow(GtfsRtFeedNotFoundException("no feed x"))
        mvc
            .perform(get("/gtfs-rt/x/trip-updates"))
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.status").value(404))
    }

    @Test
    fun `unavailable feed is 503 problem`() {
        whenever(service.bytes("f", GtfsRtKind.VEHICLE_POSITIONS)).thenThrow(GtfsRtUnavailableException("not ready"))
        mvc
            .perform(get("/gtfs-rt/f/vehicle-positions"))
            .andExpect(status().isServiceUnavailable)
            .andExpect(jsonPath("$.status").value(503))
            .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("not ready")))
    }
}
