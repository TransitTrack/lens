package eu.transittrack.rider

import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEqualTo

class StopGroupingTest {
    /** A platform [north] metres north of a fixed point. */
    private fun platform(
        stopId: String,
        name: String,
        north: Double,
        parentStation: String? = null,
    ) = Platform(stopId, name, 45.75 + north / METRES_PER_DEGREE, 21.22, null, parentStation, listOf("R1"))

    private fun ids(groups: List<StopGroup>) = groups.map { group -> group.platforms.map { it.stopId } }

    @Test
    fun `platforms with one name close together are one stop`() {
        val groups = groupPlatforms(listOf(platform("20", "Gara de Est", 80.0), platform("10", " gara de est ", 0.0)))

        assertThat(ids(groups)).isEqualTo(listOf(listOf("10", "20")))
        assertThat(groups.single().id).isEqualTo("10")
        assertThat(groups.single().name).isEqualTo("gara de est")
    }

    @Test
    fun `the same name far away is another stop`() {
        val groups = groupPlatforms(listOf(platform("10", "Centru", 0.0), platform("20", "Centru", 400.0)))

        assertThat(ids(groups)).isEqualTo(listOf(listOf("10"), listOf("20")))
    }

    @Test
    fun `a chain of platforms does not stretch one stop`() {
        val groups =
            groupPlatforms(listOf(platform("10", "Centru", 0.0), platform("20", "Centru", 200.0), platform("30", "Centru", 400.0)))

        assertThat(ids(groups)).isEqualTo(listOf(listOf("10", "20"), listOf("30")))
    }

    @Test
    fun `different names at one place are different stops`() {
        assertThat(groupPlatforms(listOf(platform("10", "Nord", 0.0), platform("20", "Sud", 0.0))).size).isEqualTo(2)
    }

    @Test
    fun `platforms of one station are one stop whatever their names`() {
        val groups =
            groupPlatforms(listOf(platform("20", "Gara, linia 2", 900.0, "GARA"), platform("10", "Gara, linia 1", 0.0, "GARA")))

        assertThat(ids(groups)).isEqualTo(listOf(listOf("10", "20")))
        assertThat(groups.single().name).isEqualTo("Gara, linia 1")
    }

    @Test
    fun `the result does not depend on the order stops are read in`() {
        val platforms = (0..5).map { platform("$it", "Centru", it * 150.0) }

        assertThat(groupPlatforms(platforms.reversed())).isEqualTo(groupPlatforms(platforms))
    }

    private companion object {
        const val METRES_PER_DEGREE = 111_195.0
    }
}
