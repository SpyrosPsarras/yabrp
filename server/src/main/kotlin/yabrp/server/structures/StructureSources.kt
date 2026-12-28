package yabrp.server.structures

import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import yabrp.server.chargers.Borders
import yabrp.server.chargers.Overpass
import yabrp.server.chargers.SHARED_DATA_SERVER
import yabrp.server.chargers.child
import yabrp.server.chargers.overpassUrl
import yabrp.server.chargers.setting
import yabrp.server.chargers.text
import yabrp.server.files.FileKeeper
import yabrp.server.files.FileStore
import yabrp.server.files.Made
import yabrp.server.files.SharedFiles
import yabrp.shared.geo.LatLon
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

private const val BOX_DEGREES = 2.0
private const val SMALLEST_BOX_DEGREES = 0.5

private const val ROADS = "^(motorway|trunk|primary|secondary|tertiary)(_link)?$"

/** Tunnels and bridges change slowly, and a country costs the free Overpass server some minutes. */
val STRUCTURES_EVERY: Duration = Duration.ofDays(30)

/** Like the chargers: the data server when there is one, unless YABRP_CHARGER_SOURCE says otherwise, and else OpenStreetMap. */
fun structureKeeper(env: Map<String, String>, client: HttpClient, store: FileStore): FileKeeper {
    val url = (env.setting("YABRP_DATA_URL") ?: SHARED_DATA_SERVER).takeIf { env.setting("YABRP_CHARGER_SOURCE") in listOf(null, "shared") }
    if (url == null) return overpassStructureKeeper(env, client, store)
    val shared = SharedFiles(client, url)
    return FileKeeper(store, STRUCTURE_FILES, STRUCTURES_EVERY) { shared.file(STRUCTURE_FILES, it, store.find(STRUCTURE_FILES.name, it)?.bytes) }
}

/** Straight from OpenStreetMap, as the data server does it. */
fun overpassStructureKeeper(env: Map<String, String>, client: HttpClient, store: FileStore): FileKeeper {
    val osm = OverpassStructures(client, overpassUrl(env))
    return FileKeeper(store, STRUCTURE_FILES, STRUCTURES_EVERY) { osm.make(it) }
}

/**
 * Asks an Overpass server box by box, because it takes too long for a whole country. One request at a time. After a failure the boxes
 * that are done stay, so the next try is shorter.
 */
class OverpassStructures(client: HttpClient, url: String, private val pause: suspend (kotlin.time.Duration) -> Unit = { delay(it) }) {
    private val overpass = Overpass(client, url, pause)
    private val log = LoggerFactory.getLogger("yabrp.structures")
    /** What Overpass has in a box. [roads] are the points that ferries share with roads. */
    private class Part(val ways: List<Way>, val ferries: List<FerryWay>, val roads: List<LatLon>)

    private val done = ConcurrentHashMap<String, MutableMap<Borders.Box, Part>>()

    /** The file of a country. */
    suspend fun make(country: String): Made {
        val ready = done.getOrPut(country) { ConcurrentHashMap() }
        val boxes = Borders.boxes(country, BOX_DEGREES)
        for (box in boxes) if (box !in ready) ready[box] = part(box)
        // A long tunnel can be in two boxes. In the sea and on the border there is no country, and nothing gets lost there.
        val parts = boxes.map(ready::getValue)
        val ways = parts.flatMap { it.ways }.distinctBy { it.line }
            .filter { way -> Borders.at(way.line[way.line.size / 2]).let { it == null || it == country } }
        val crossings = ferries(parts.flatMap { it.ferries }.distinctBy { it.line }, parts.flatMap { it.roads }.toSet())
            .filter { ferry -> ferry.line.run { listOf(first(), this[size / 2], last()) }.mapNotNull(Borders::at).let { it.isEmpty() || country in it } }
        return Made(writeStructures(country, structures(ways), crossings)).also { done -= country }
    }

    /** Overpass gave up on a box, and not because others kept it busy. */
    private class TooMuch(message: String) : Exception(message)

    private suspend fun part(box: Borders.Box): Part {
        val size = box.north - box.south
        return try {
            ask(box)
        } catch (e: TooMuch) {
            check(size > SMALLEST_BOX_DEGREES) { "Overpass did not give the tunnels: ${e.message}" }
            log.info("A box of {} degrees was too much for Overpass. It gets four smaller ones", size)
            pause(30.seconds)
            val (lat, lon) = (box.south + box.north) / 2 to (box.west + box.east) / 2
            listOf(
                Borders.Box(box.south, box.west, lat, lon), Borders.Box(box.south, lon, lat, box.east),
                Borders.Box(lat, box.west, box.north, lon), Borders.Box(lat, lon, box.north, box.east),
            ).map { part(it) }.let { four -> Part(four.flatMap { it.ways }, four.flatMap { it.ferries }, four.flatMap { it.roads }) }
        }
    }

    private suspend fun ask(box: Borders.Box): Part {
        val query = """
            [out:json][timeout:170][bbox:${box.south},${box.west},${box.north},${box.east}];
            (way[highway~"$ROADS"][tunnel][tunnel!=no];way[highway~"$ROADS"][bridge][bridge!=no];);
            out tags geom;
            way[route=ferry]->.ferries;
            .ferries out tags geom;
            node(w.ferries)->.places;
            way(bn.places)[highway][route!=ferry]->.roads;
            node.places(w.roads);
            out skel;
        """.trimIndent()
        val reply = overpass.ask(query)
        val root = Json.parseToJsonElement(reply).jsonObject
        // Overpass reports a timeout with status 200, a remark and only a part of the ways.
        root.text("remark")?.let { throw TooMuch("Overpass did not finish: $it") }
        val (ferries, ways) = root.getValue("elements").jsonArray.map { it.jsonObject }.partition { it.child("tags")?.text("route") == "ferry" }
        return Part(ways.mapNotNull(::way), ferries.mapNotNull(::ferry), ways.filter { it.text("type") == "node" }.mapNotNull(::place))
    }

    private fun way(element: JsonObject): Way? {
        val tags = element.child("tags") ?: return null
        val line = line(element)
        return Way(tags.text("tunnel"), tags.text("bridge"), tags.text("layer")?.toIntOrNull(), line).takeIf { line.size > 1 }
    }

    private fun ferry(element: JsonObject): FerryWay? {
        val tags = element.child("tags").orEmpty().mapNotNull { (key, value) -> (value as? JsonPrimitive)?.let { key to it.content } }.toMap()
        val line = line(element)
        return FerryWay(tags["name"], crossingSeconds(tags["duration"]), line).takeIf { line.size > 1 && takesCars(tags) }
    }

    private fun line(element: JsonObject) = element["geometry"]?.jsonArray.orEmpty().mapNotNull { point -> (point as? JsonObject)?.let(::place) }

    private fun place(point: JsonObject): LatLon? = LatLon(point.text("lat")?.toDoubleOrNull() ?: return null, point.text("lon")?.toDoubleOrNull() ?: return null)
}
