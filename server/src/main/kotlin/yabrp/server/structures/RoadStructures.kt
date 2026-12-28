package yabrp.server.structures

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import yabrp.server.chargers.Borders
import yabrp.server.chargers.OSM_CREDIT
import yabrp.server.osm.OsmFiles
import yabrp.shared.geo.LatLon
import java.nio.file.Path

/** The tunnels and long bridges of the main roads. */
class RoadStructures(dir: Path, fetch: suspend OsmFiles<*>.(country: String) -> ByteArray) : OsmFiles<Packed>(dir, "tunnels and bridges", ::packedStructures, fetch = fetch) {
    /** [missing] are countries on the road without data yet. Nobody knows about tunnels there. */
    class Found(val stretches: List<Stretch>, val missing: Set<String>)

    /** What a plan must show when it used this. */
    val credit = "Tunnels and bridges: $OSM_CREDIT"

    /** Where the road runs in a tunnel or on a long bridge. The parameters are those of [through]. Never waits for a network. */
    suspend fun along(line: List<LatLon>, withinM: Double = 8.0, along: List<Double>? = null): Found = withContext(Dispatchers.Default) {
        val on = Borders.along(line)
        val known = countries
        // All that are here, because a bridge between two countries is in the file of one.
        Found(line.through(known.values.flatMap { it.things }, withinM, along), on - known.keys)
    }
}
