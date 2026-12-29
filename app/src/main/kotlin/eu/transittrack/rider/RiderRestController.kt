package eu.transittrack.rider

import org.springframework.core.io.Resource
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.rest.found
import eu.transittrack.rider.generated.api.NetworkApi
import eu.transittrack.rider.generated.model.RiderNetwork
import eu.transittrack.rider.generated.model.RiderRouteDetail

/** The public, read-only API of the rider app (`api-contract/rider-openapi.yaml`). */
@RestController
@RequestMapping("/rider/v1")
@ConditionalOnRole(Role.API)
class RiderRestController(
    private val gate: RiderFeedGate,
    private val networks: RiderNetworkService,
) : NetworkApi {
    override fun riderNetwork(feedCode: String): ResponseEntity<RiderNetwork> = ResponseEntity.ok(networks.network(gate.open(feedCode)))

    override fun riderRoute(
        feedCode: String,
        routeId: String,
    ): ResponseEntity<RiderRouteDetail> = found(networks.route(gate.open(feedCode), routeId)) { it }

    override fun riderGeometry(feedCode: String): ResponseEntity<Resource> = TODO("Task 3")
}
