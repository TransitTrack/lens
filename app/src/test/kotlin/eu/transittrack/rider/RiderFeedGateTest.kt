package eu.transittrack.rider

import kotlin.test.Test

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

import eu.transittrack.gtfs.feed.FeedNotFoundException
import eu.transittrack.gtfs.read.RevisionResolver

class RiderFeedGateTest {
    private val resolver = mock<RevisionResolver>()
    private val gate = RiderFeedGate(RiderProperties(feeds = mapOf("stpt" to RiderProperties.Feed(minAppVersion = "1.2.0"))), resolver)

    @Test
    fun `listed agency opens on its active revision`() {
        whenever(resolver.resolve("stpt", null)).thenReturn(7L)

        assertThat(gate.open("stpt")).isEqualTo(RiderFeed("stpt", 7, "1.2.0"))
    }

    @Test
    fun `unlisted agency is not found and is never looked up`() {
        assertFailure { gate.open("pks") }.isInstanceOf<FeedNotFoundException>()
        verifyNoInteractions(resolver)
    }
}
