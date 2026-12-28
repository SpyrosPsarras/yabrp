package yabrp.server.structures

import yabrp.server.planner.ElevationSource
import yabrp.server.planner.Tunnels
import yabrp.shared.geo.LatLon

/** The heights of [ground], with the tunnels and bridges that [structures] knows. [withinM] is how far its roads may be from those of OpenStreetMap. */
class KnownTunnels(private val ground: ElevationSource, private val structures: RoadStructures, private val withinM: Double) : ElevationSource by ground {
    override val credit get() = listOfNotNull(ground.credit, structures.credit).joinToString(". ")

    override suspend fun tunnels(line: List<LatLon>, along: List<Double>) =
        structures.along(line, withinM, along).let { found -> Tunnels(found.stretches.map { it.fromM..it.toM }, found.missing.isEmpty()) }
}
