package eu.transittrack.predict.model

import java.time.Instant
import kotlin.test.BeforeTest
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isCloseTo
import assertk.assertions.isEqualTo
import org.jetbrains.exposed.v1.jdbc.Database
import org.springframework.beans.factory.annotation.Autowired

import eu.transittrack.gtfs.support.PostgresSliceTest
import eu.transittrack.predict.PredictionAlgorithm
import eu.transittrack.support.PostgresPerMethodTest
import eu.transittrack.support.insertAvlFeed

@PostgresSliceTest
class EarlyErrorsTest(
    @Autowired val accuracies: PredictionAccuracyRepository,
    @Autowired val db: Database,
) : PostgresPerMethodTest() {
    private val since = Instant.parse("2026-12-01T00:00:00Z")

    @BeforeTest
    fun seedFeeds() {
        db.insertAvlFeed(1, "feed-1")
        db.insertAvlFeed(2, "feed-2")
    }

    private fun save(
        errorSec: Int?,
        feedCode: String = "feed-1",
        algorithm: PredictionAlgorithm = PredictionAlgorithm.KALMAN,
        createdAt: Instant = since.plusSeconds(60),
        horizonSec: Int? = 300,
    ) = accuracies.save(
        PredictionAccuracy(
            feedCode = feedCode, vehicleId = "v", tripRowId = 1, stopPathIndex = 1, algorithm = algorithm,
            predictedTs = since, actualTs = since, errorSec = errorSec, absErrorSec = errorSec?.let(Math::abs),
            createdAt = createdAt, horizonSec = horizonSec,
        ),
    )

    @Test
    fun `gives the earliest tenth per lead time, for one feed and algorithm`() {
        (-100..-10 step 10).forEach { save(it) }
        save(-900, feedCode = "feed-2")
        save(-900, algorithm = PredictionAlgorithm.SCHEDULE_ADHERENCE)
        save(-900, createdAt = since.minusSeconds(60))
        save(-900, horizonSec = null)
        save(null)

        val error = accuracies.earlyErrors("feed-1", PredictionAlgorithm.KALMAN, since).single()

        assertThat(error.horizonSec).isEqualTo(300)
        assertThat(error.sampleCount).isEqualTo(10)
        assertThat(error.p10ErrorSec).isCloseTo(-91.0, 0.001)
    }
}
