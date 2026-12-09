package eu.transittrack.gtfsrt

import com.google.protobuf.TextFormat
import com.google.protobuf.util.JsonFormat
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
    /**
     * `format`: absent (or `pb`) is the protobuf consumers poll; `text` (or `debug=true`) the protobuf text
     * format and `json` the canonical protobuf JSON mapping, both built fresh for humans and the web app's
     * GTFS-RT debugger.
     */
    @GetMapping("/{feedCode}/trip-updates")
    fun tripUpdates(
        @PathVariable feedCode: String,
        @RequestParam(defaultValue = "false") debug: Boolean,
        @RequestParam(required = false) format: String?,
    ): ResponseEntity<*> = feed(feedCode, GtfsRtKind.TRIP_UPDATES, debug, format)

    @GetMapping("/{feedCode}/vehicle-positions")
    fun vehiclePositions(
        @PathVariable feedCode: String,
        @RequestParam(defaultValue = "false") debug: Boolean,
        @RequestParam(required = false) format: String?,
    ): ResponseEntity<*> = feed(feedCode, GtfsRtKind.VEHICLE_POSITIONS, debug, format)

    private fun feed(
        feedCode: String,
        kind: GtfsRtKind,
        debug: Boolean,
        format: String?,
    ): ResponseEntity<*> =
        when {
            format == "json" -> {
                ResponseEntity
                    .ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(JsonFormat.printer().print(service.message(feedCode, kind)))
            }

            debug || format == "text" -> {
                ResponseEntity
                    .ok()
                    .contentType(MediaType.TEXT_PLAIN)
                    .body(TextFormat.printer().printToString(service.message(feedCode, kind)))
            }

            format == null || format == "pb" -> {
                ResponseEntity
                    .ok()
                    .contentType(PROTOBUF)
                    .body(service.bytes(feedCode, kind))
            }

            else -> {
                ResponseEntity
                    .badRequest()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(
                        Problem(
                            title = "Bad Request",
                            status = HttpStatus.BAD_REQUEST.value(),
                            detail = "unknown format '$format': use pb, text or json",
                        ),
                    )
            }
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
