package eu.transittrack.rider

import org.springframework.core.io.ByteArrayResource
import org.springframework.core.io.Resource
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.ErrorResponse
import org.springframework.web.bind.ServletRequestBindingException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.rest.found
import eu.transittrack.rider.generated.api.DeparturesApi
import eu.transittrack.rider.generated.api.NetworkApi
import eu.transittrack.rider.generated.api.VehiclesApi
import eu.transittrack.rider.generated.model.Problem
import eu.transittrack.rider.generated.model.RiderDayTimetable
import eu.transittrack.rider.generated.model.RiderDepartures
import eu.transittrack.rider.generated.model.RiderNetwork
import eu.transittrack.rider.generated.model.RiderRouteDetail
import eu.transittrack.rider.generated.model.RiderVehicle

/** The public, read-only API of the rider app (`api-contract/rider-openapi.yaml`). */
@RestController
@RequestMapping("/rider/v1")
@ConditionalOnRole(Role.API)
class RiderRestController(
    private val gate: RiderFeedGate,
    private val networks: RiderNetworkService,
    private val departures: DepartureService,
    private val timetables: DayTimetableService,
    private val vehicles: RiderVehicleService,
) : NetworkApi,
    DeparturesApi,
    VehiclesApi {
    override fun riderNetwork(feedCode: String): ResponseEntity<RiderNetwork> =
        ResponseEntity
            .ok()
            .cacheControl(CacheControl.noCache())
            .body(networks.network(gate.open(feedCode)))

    override fun riderRoute(
        feedCode: String,
        routeId: String,
    ): ResponseEntity<RiderRouteDetail> = found(networks.route(gate.open(feedCode), routeId)) { it }

    override fun riderGeometry(feedCode: String): ResponseEntity<Resource> {
        val gzipped = networks.geometry(gate.open(feedCode))
        return ResponseEntity
            .ok()
            .cacheControl(CacheControl.noCache())
            .header(HttpHeaders.CONTENT_TYPE, "application/geo+json")
            .header(HttpHeaders.CONTENT_ENCODING, "gzip")
            .body(ByteArrayResource(gzipped))
    }

    override fun riderDepartures(
        feedCode: String,
        stopIds: List<String>,
        routeId: String?,
    ): ResponseEntity<RiderDepartures> {
        val feed = gate.open(feedCode)
        val asked = ids("stopIds", stopIds, MAX_STOPS)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(departures.departures(feed, asked, routeId))
    }

    override fun riderTimetable(
        feedCode: String,
        stopIds: List<String>,
        day: Int,
    ): ResponseEntity<RiderDayTimetable> {
        val feed = gate.open(feedCode)
        val asked = ids("stopIds", stopIds, MAX_STOPS)
        require(day in 0..MAX_DAY) { "day must be between 0 and $MAX_DAY" }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(timetables.timetable(feed, asked, day))
    }

    override fun riderVehicles(
        feedCode: String,
        routeIds: List<String>?,
    ): ResponseEntity<List<RiderVehicle>> {
        val feed = gate.open(feedCode)
        val asked = routeIds?.let { ids("routeIds", it, MAX_ROUTES).toSet() }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(vehicles.vehicles(feed, asked))
    }

    private fun ids(
        name: String,
        given: List<String>,
        max: Int,
    ): List<String> {
        val ids = given.filter { it.isNotBlank() }
        require(ids.isNotEmpty()) { "$name needs at least one id" }
        require(ids.size <= max) { "$name takes at most $max ids" }
        return ids
    }

    /** Spring's own errors (unknown line, missing parameter) as problems too, like the ones `RestExceptionHandler` maps. */
    @ExceptionHandler(ResponseStatusException::class, ServletRequestBindingException::class)
    fun springError(ex: Exception): ResponseEntity<Problem> {
        val problem = (ex as ErrorResponse).body
        return ResponseEntity
            .status(problem.status)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(Problem(title = problem.title ?: "Error", status = problem.status, detail = problem.detail))
    }

    private companion object {
        const val MAX_STOPS = 30
        const val MAX_ROUTES = 20
        const val MAX_DAY = 6
    }
}
