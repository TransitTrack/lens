package eu.transittrack.gtfsrt

import com.google.protobuf.TextFormat
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.rest.generated.model.Problem

@RestController
@RequestMapping("/gtfs-rt")
@ConditionalOnRole(Role.API)
@ConditionalOnExpression("\${transittrack.avl.enabled:false} and \${transittrack.gtfs-rt.enabled:true}")
class GtfsRtController(
    private val service: GtfsRtFeedService,
) {
    @GetMapping("/{feedCode}/trip-updates")
    fun tripUpdates(
        @PathVariable feedCode: String,
        @RequestParam(defaultValue = "false") debug: Boolean,
    ): ResponseEntity<*> = feed(feedCode, GtfsRtKind.TRIP_UPDATES, debug)

    @GetMapping("/{feedCode}/vehicle-positions")
    fun vehiclePositions(
        @PathVariable feedCode: String,
        @RequestParam(defaultValue = "false") debug: Boolean,
    ): ResponseEntity<*> = feed(feedCode, GtfsRtKind.VEHICLE_POSITIONS, debug)

    private fun feed(
        feedCode: String,
        kind: GtfsRtKind,
        debug: Boolean,
    ): ResponseEntity<*> =
        if (debug) {
            ResponseEntity
                .ok()
                .contentType(MediaType.TEXT_PLAIN)
                .body(TextFormat.printer().printToString(service.message(feedCode, kind)))
        } else {
            ResponseEntity
                .ok()
                .contentType(PROTOBUF)
                .body(service.bytes(feedCode, kind))
        }

    @ExceptionHandler(GtfsRtFeedNotFoundException::class)
    fun notFound(ex: GtfsRtFeedNotFoundException) = problem(HttpStatus.NOT_FOUND, "Not Found", ex)

    @ExceptionHandler(GtfsRtUnavailableException::class)
    fun unavailable(ex: GtfsRtUnavailableException) = problem(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", ex)

    private fun problem(
        status: HttpStatus,
        title: String,
        ex: RuntimeException,
    ): ResponseEntity<Problem> =
        ResponseEntity
            .status(status)
            .contentType(MediaType.APPLICATION_JSON)
            .body(Problem(title = title, status = status.value(), detail = ex.message))

    private companion object {
        val PROTOBUF: MediaType = MediaType.parseMediaType("application/x-protobuf")
    }
}
