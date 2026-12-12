package eu.transittrack.reports.read

import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

import eu.transittrack.reports.model.StopPassage

/** The reports page asks for several whole-feed summaries at once: they share one derivation. */
class AdherenceWholeFeedSharingTest {
    private val day = LocalDate.of(2026, 12, 12)

    private fun passage(
        tripId: String,
        blockId: String,
        adherence: Int,
    ) = StopPassage(
        tripId = tripId, routeId = "R1", blockId = blockId, serviceDate = day, stopId = "S1", stopName = null,
        stopPathIndex = 0, scheduledSec = 0, observedSec = adherence, adherenceSec = adherence, vehicleId = "bus",
        vehicleLabel = null, direction = null, occupancyStatus = null,
    )

    @Test
    fun `concurrent whole-feed summaries derive once, and a later one derives again`() {
        val derivation = mock<StopPassageDerivationService>()
        val calls = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        whenever(derivation.derive(eq("f"), eq(day), eq(day), anyOrNull(), anyOrNull())).thenAnswer {
            calls.incrementAndGet()
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            listOf(passage("T1", "B1", 30), passage("T2", "B1", -90))
        }
        val service = AdherenceReadService(derivation, mock(), mock(), mock())
        val pool = Executors.newFixedThreadPool(2)
        try {
            val trips = pool.submit<Int> { service.allTripsAdherence("f", null, "2026-12-12", "2026-12-12").size }
            started.await(5, TimeUnit.SECONDS)
            val blocks = pool.submit<Int> { service.allBlocksAdherence("f", null, "2026-12-12", "2026-12-12").size }
            // Give the second request time to find the first derivation under way.
            Thread.sleep(200)
            release.countDown()

            assertThat(trips.get(5, TimeUnit.SECONDS)).isEqualTo(2)
            assertThat(blocks.get(5, TimeUnit.SECONDS)).isEqualTo(1)
            assertThat(calls.get()).isEqualTo(1)

            service.allBlocksAdherence("f", null, "2026-12-12", "2026-12-12")
            assertThat(calls.get()).isEqualTo(2)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a failed derivation fails every request that waited for it`() {
        val derivation = mock<StopPassageDerivationService>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        whenever(derivation.derive(any(), any(), any(), anyOrNull(), anyOrNull())).thenAnswer {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            throw IllegalArgumentException("no avl feed 'f'")
        }
        val service = AdherenceReadService(derivation, mock(), mock(), mock())
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit { service.allBlocksAdherence("f", null, "2026-12-12", "2026-12-12") }
            started.await(5, TimeUnit.SECONDS)
            val second = pool.submit { service.allTripsAdherence("f", null, "2026-12-12", "2026-12-12") }
            Thread.sleep(200)
            release.countDown()

            for (request in listOf(first, second)) {
                assertFailure { request.get(5, TimeUnit.SECONDS) }
                    .transform { it.cause!! }
                    .isInstanceOf<IllegalArgumentException>()
                    .hasMessage("no avl feed 'f'")
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
