package eu.transittrack.rider

import java.util.Base64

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
import eu.transittrack.rider.generated.model.Problem
import eu.transittrack.rider.generated.model.RiderDepartures
import eu.transittrack.rider.generated.model.RiderNetwork
import eu.transittrack.rider.generated.model.RiderRouteDetail
import eu.transittrack.schedule.read.FeedGeometryService

/** The public, read-only API of the rider app (`api-contract/rider-openapi.yaml`). */
@RestController
@RequestMapping("/rider/v1")
@ConditionalOnRole(Role.API)
class RiderRestController(
    private val gate: RiderFeedGate,
    private val networks: RiderNetworkService,
    private val geometry: FeedGeometryService,
    private val departures: DepartureService,
) : NetworkApi,
    DeparturesApi {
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
        val feed = gate.open(feedCode)
        val gzipped = Base64.getDecoder().decode(geometry.feedGeometry(feed.code, feed.revisionId.toString()))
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
    ): ResponseEntity<RiderDepartures> {
        val feed = gate.open(feedCode)
        val asked = stopIds.filter { it.isNotBlank() }
        require(asked.isNotEmpty()) { "stopIds needs at least one stop" }
        require(asked.size <= MAX_STOPS) { "stopIds takes at most $MAX_STOPS stops" }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(departures.departures(feed, asked))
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
    }
}
