package yabrp.server.structures

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import yabrp.server.chargers.Borders
import yabrp.server.chargers.OSM_CREDIT
import yabrp.server.files.FileStore
import yabrp.server.files.StoredFile
import yabrp.shared.geo.LatLon
import java.util.concurrent.ConcurrentHashMap

/** The tunnels and long bridges of the main roads, from the country files in the [store]. */
class RoadStructures(private val store: FileStore) {
    /** [missing] are countries on the road without data yet. Nobody knows about tunnels there. */
    class Found(val stretches: List<Stretch>, val missing: Set<String>)

    /** What a plan must show when it used this. */
    val credit = "Tunnels and bridges: $OSM_CREDIT"

    private val read = ConcurrentHashMap<String, Pair<StoredFile, List<Packed>>>()

    /** Reads a file once. */
    private fun packed(file: StoredFile) = read.compute(file.entry.country) { country, old ->
        old?.takeIf { it.first === file } ?: (file to packedStructures(file.bytes, country))
    }!!.second

    /** Where the road runs in a tunnel or on a long bridge. The parameters are those of [through]. Never waits for a network. */
    suspend fun along(line: List<LatLon>, withinM: Double = 8.0, along: List<Double>? = null): Found = withContext(Dispatchers.Default) {
        val known = store.all.filter { it.entry.kind == STRUCTURE_FILES.name }
        // All that are here, because a bridge between two countries is in the file of one.
        Found(line.through(known.flatMap(::packed), withinM, along), Borders.along(line) - known.map { it.entry.country }.toSet())
    }
}
