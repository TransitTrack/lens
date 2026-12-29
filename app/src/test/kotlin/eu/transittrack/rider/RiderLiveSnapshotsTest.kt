package eu.transittrack.rider

import java.time.Clock
import java.time.Duration
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEqualTo
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.predict.PredictProperties

class RiderLiveSnapshotsTest {
    private val avlFeeds = mock<AvlFeedRepository>()
    private val snapshots =
        RiderLiveSnapshots(
            avlFeeds, mock(), mock(), mock(), mock(), PredictProperties(), Clock.systemUTC(),
            RiderProperties(liveCacheTtl = Duration.ofMinutes(5)),
        )

    @Test
    fun `a failed read leaves riders the timetable and is tried again`() {
        whenever(avlFeeds.findByGtfsFeedCode("g")).thenThrow(IllegalStateException("database away"))

        assertThat(snapshots.of("g", 1).snapshot).isEqualTo(LiveSnapshot.EMPTY)
        snapshots.of("g", 1)

        verify(avlFeeds, times(2)).findByGtfsFeedCode("g")
    }

    @Test
    fun `one read serves many requests`() {
        whenever(avlFeeds.findByGtfsFeedCode("g")).thenReturn(emptyList())

        repeat(3) { snapshots.of("g", 1) }

        verify(avlFeeds, times(1)).findByGtfsFeedCode("g")
    }
}
