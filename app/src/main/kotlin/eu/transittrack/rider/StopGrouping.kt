package eu.transittrack.rider

import eu.transittrack.geo.algorithm.haversineDistance

/** One boarding place of the timetable (a GTFS stop), with the lines calling there. */
data class Platform(
    val stopId: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val code: String?,
    val parentStation: String?,
    val routeIds: List<String>,
)

/** A stop as riders know it: usually the platforms on both sides of a street. */
data class StopGroup(
    val id: String,
    val name: String,
    val platforms: List<Platform>,
)

/** Platforms of one name further apart than this are different places (villages share names such as "Centru"). */
private const val SAME_STOP_M = 300.0

/**
 * Groups platforms into stops: those of one parent station together, the others by name and distance.
 * A platform joins a stop only when it's near **every** platform already in it, so a row of equally named
 * platforms along a street doesn't grow into one endless stop.
 */
fun groupPlatforms(platforms: List<Platform>): List<StopGroup> {
    val groups = LinkedHashMap<String, MutableList<MutableList<Platform>>>()
    for (platform in platforms.sortedBy { it.stopId }) {
        val station = platform.parentStation?.takeIf { it.isNotBlank() }
        val candidates = groups.getOrPut(station?.let { "station:$it" } ?: "name:${platform.name.trim().lowercase()}") { mutableListOf() }
        val group = candidates.firstOrNull { members -> station != null || members.all { near(it, platform) } }
        if (group != null) group += platform else candidates += mutableListOf(platform)
    }
    return groups.values
        .flatten()
        .map { members -> StopGroup(members.first().stopId, members.first().name.trim(), members) }
        .sortedBy { it.id }
}

private fun near(
    a: Platform,
    b: Platform,
): Boolean = haversineDistance(a.lat, a.lon, b.lat, b.lon) <= SAME_STOP_M
