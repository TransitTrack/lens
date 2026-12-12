package eu.transittrack.predict.api

import java.time.LocalDate
import java.time.format.DateTimeParseException

import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.predict.learn.DayType
import eu.transittrack.predict.learn.TimeBand
import eu.transittrack.predict.read.HeadwayReadService
import eu.transittrack.predict.read.PredictionReadService
import eu.transittrack.predict.read.PredictionReplayService
import eu.transittrack.rest.generated.api.PredictionsApi
import eu.transittrack.rest.generated.model.Headway
import eu.transittrack.rest.generated.model.PredictionAccuracySummary
import eu.transittrack.rest.generated.model.PredictionAlgorithm
import eu.transittrack.rest.generated.model.PredictionDayType
import eu.transittrack.rest.generated.model.PredictionTimeBand
import eu.transittrack.rest.generated.model.Problem
import eu.transittrack.rest.generated.model.StopPrediction
import eu.transittrack.rest.generated.model.TripPredictionAccuracy
import eu.transittrack.rest.generated.model.TripPredictionReplay

@RestController
@RequestMapping("/api/v1")
@ConditionalOnRole(Role.API)
class PredictionsRestController(
    private val read: PredictionReadService,
    private val headways: HeadwayReadService,
    private val replays: PredictionReplayService,
) : PredictionsApi {
    @ExceptionHandler(ResponseStatusException::class)
    fun error(ex: ResponseStatusException): ResponseEntity<Problem> =
        ResponseEntity
            .status(ex.statusCode)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(Problem(title = "Bad Request", status = ex.statusCode.value(), detail = ex.reason))

    private fun <T, R> page(
        offset: Int,
        limit: Int,
        get: () -> List<T>,
        convert: (T) -> R,
    ): ResponseEntity<List<R>> {
        if (offset < 0 || limit !in 1..500) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid offset or limit")
        val rows = get()
        return ResponseEntity.ok().header("X-Total-Count", rows.size.toString()).body(rows.drop(offset).take(limit).map(convert))
    }

    override fun headway(
        feedCode: String,
        stopId: String,
        routeId: String,
        directionId: Int?,
        algorithm: PredictionAlgorithm?,
    ): ResponseEntity<Headway> {
        val x = headways
            .headway(
                feedCode, stopId, routeId, directionId,
                algorithm?.let {
                    eu.transittrack.predict.PredictionAlgorithm
                        .valueOf(it.name)
                },
            )
        return ResponseEntity.ok(x)
    }

    override fun vehiclePredictions(
        feedCode: String,
        vehicleId: String,
        algorithm: PredictionAlgorithm?,
        offset: Int,
        limit: Int,
    ): ResponseEntity<List<StopPrediction>> =
        page(offset, limit, {
            read
                .vehiclePredictions(
                    feedCode, vehicleId,
                    algorithm?.let {
                        eu.transittrack.predict.PredictionAlgorithm
                            .valueOf(it.name)
                    },
                )
        }) { it }

    override fun stopPredictions(
        feedCode: String,
        stopId: String,
        routeId: String?,
        directionId: Int?,
        algorithm: PredictionAlgorithm?,
        offset: Int,
        limit: Int,
    ): ResponseEntity<List<StopPrediction>> =
        page(offset, limit, {
            read
                .stopPredictions(
                    feedCode, stopId, routeId, directionId,
                    algorithm?.let {
                        eu.transittrack.predict.PredictionAlgorithm
                            .valueOf(it.name)
                    },
                )
        }) { it }

    override fun predictionAccuracy(
        feedCode: String,
        algorithm: PredictionAlgorithm?,
        sinceDays: Int,
        startDate: String?,
        endDate: String?,
        routeId: String?,
        directionId: Int?,
        dayType: PredictionDayType?,
        timeBand: PredictionTimeBand?,
        offset: Int,
        limit: Int,
    ): ResponseEntity<List<PredictionAccuracySummary>> {
        if (sinceDays <= 0) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "sinceDays must be positive")
        val dates = accuracyDates(startDate, endDate)
        return page(offset, limit, {
            read
                .predictionAccuracy(
                    feedCode,
                    algorithm?.let {
                        eu.transittrack.predict.PredictionAlgorithm
                            .valueOf(it.name)
                    },
                    sinceDays, routeId, directionId, dayType?.let { DayType.valueOf(it.name) },
                    timeBand?.let {
                        TimeBand
                            .valueOf(it.name)
                    },
                    dates,
                )
        }) { it }
    }

    override fun tripPredictionAccuracy(
        feedCode: String,
        routeId: String,
        serviceDate: String,
        offset: Int,
        limit: Int,
    ): ResponseEntity<List<TripPredictionAccuracy>> {
        val date = serviceDate(serviceDate)
        return page(offset, limit, { replays.tripAccuracy(feedCode, routeId, date) }) { it }
    }

    override fun tripPredictionReplay(
        feedCode: String,
        tripId: String,
        serviceDate: String,
    ): ResponseEntity<TripPredictionReplay> {
        val replay = replays.tripReplay(feedCode, tripId, serviceDate(serviceDate))
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "No scored predictions for trip '$tripId' on $serviceDate")
        return ResponseEntity.ok(replay)
    }

    private fun serviceDate(value: String): LocalDate =
        try {
            LocalDate.parse(value)
        } catch (ex: DateTimeParseException) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Dates must be in ISO-8601 format", ex)
        }

    /** The inclusive date range [startDate]..[endDate], both or neither given; `null` when neither is. */
    private fun accuracyDates(
        startDate: String?,
        endDate: String?,
    ): ClosedRange<LocalDate>? {
        if (startDate == null && endDate == null) return null
        if (startDate == null || endDate == null) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "startDate and endDate must be given together")
        }
        val range = try {
            LocalDate.parse(startDate)..LocalDate.parse(endDate)
        } catch (ex: DateTimeParseException) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Dates must be in ISO-8601 format", ex)
        }
        if (range.isEmpty()) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "End date must not be before start date")
        return range
    }
}
