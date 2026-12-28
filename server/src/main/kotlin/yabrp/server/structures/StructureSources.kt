package yabrp.server.structures

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import yabrp.server.chargers.Borders
import yabrp.server.chargers.SHARED_DATA_SERVER
import yabrp.server.chargers.child
import yabrp.server.chargers.fileJson
import yabrp.server.chargers.overpassUrl
import yabrp.server.chargers.setting
import yabrp.server.chargers.sha256
import yabrp.server.chargers.text
import yabrp.server.chargers.textOrFail
import yabrp.shared.geo.LatLon
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val MAX_LIST_BYTES = 1_000_000
private const val BOX_DEGREES = 2.0
private const val SMALLEST_BOX_DEGREES = 0.5

/** So many times it waits for a busy server, a minute longer each time. */
private const val PAUSES = 3
private const val ROADS = "^(motorway|trunk|primary|secondary|tertiary)(_link)?$"

/** Like the chargers: the data server when there is one, unless YABRP_CHARGER_SOURCE says otherwise, and else OpenStreetMap. */
fun structureSource(env: Map<String, String>, client: HttpClient): suspend RoadStructures.(String) -> ByteArray {
    val url = (env.setting("YABRP_DATA_URL") ?: SHARED_DATA_SERVER).takeIf { env.setting("YABRP_CHARGER_SOURCE") in listOf(null, "shared") }
    if (url != null) return SharedStructures(client, url).let { shared -> { country -> shared.file(country, bytes(country)) } }
    return overpassStructures(env, client)
}

/** Straight from OpenStreetMap, as the data server does it. */
fun overpassStructures(env: Map<String, String>, client: HttpClient): suspend RoadStructures.(String) -> ByteArray =
    OverpassStructures(client, overpassUrl(env)).let { osm -> { country -> writeStructures(country, osm.structures(country)) } }

/**
 * Asks an Overpass server box by box, because it takes too long for a whole country. One request at a time. After a failure the boxes
 * that are done stay, so the next try is shorter.
 */
class OverpassStructures(private val client: HttpClient, private val url: String, private val pause: suspend (Duration) -> Unit = { delay(it) }) {
    private val log = LoggerFactory.getLogger("yabrp.structures")
    private val done = ConcurrentHashMap<String, MutableMap<Borders.Box, List<Way>>>()

    suspend fun structures(country: String): List<Structure> {
        val ready = done.getOrPut(country) { ConcurrentHashMap() }
        val boxes = Borders.boxes(country, BOX_DEGREES)
        for (box in boxes) if (box !in ready) ready[box] = ways(box)
        // A long tunnel can be in two boxes. In the sea and on the border there is no country, and nothing gets lost there.
        val ways = boxes.flatMap(ready::getValue).distinctBy { it.line }
            .filter { way -> Borders.at(way.line[way.line.size / 2]).let { it == null || it == country } }
        return structures(ways).also { done -= country }
    }

    /** Overpass gave up on a box, and not because others kept it busy. */
    private class TooMuch(message: String) : Exception(message)

    private suspend fun patient(box: Borders.Box): List<Way> {
        for (minutes in 1..PAUSES) {
            try {
                return ask(box)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TooMuch) {
                throw e
            } catch (_: Exception) { // Busy, or no connection.
                pause(minutes.minutes)
            }
        }
        return ask(box)
    }

    private suspend fun ways(box: Borders.Box): List<Way> {
        val size = box.north - box.south
        return try {
            patient(box)
        } catch (e: TooMuch) {
            check(size > SMALLEST_BOX_DEGREES) { "Overpass did not give the tunnels: ${e.message}" }
            log.info("A box of {} degrees was too much for Overpass. It gets four smaller ones", size)
            pause(30.seconds)
            val (lat, lon) = (box.south + box.north) / 2 to (box.west + box.east) / 2
            listOf(
                Borders.Box(box.south, box.west, lat, lon), Borders.Box(box.south, lon, lat, box.east),
                Borders.Box(lat, box.west, box.north, lon), Borders.Box(lat, lon, box.north, box.east),
            ).flatMap { ways(it) }
        }
    }

    private suspend fun ask(box: Borders.Box): List<Way> {
        val query = """
            [out:json][timeout:170][bbox:${box.south},${box.west},${box.north},${box.east}];
            (way[highway~"$ROADS"][tunnel][tunnel!=no];way[highway~"$ROADS"][bridge][bridge!=no];);
            out tags geom;
        """.trimIndent()
        val reply = client.submitForm(url, parameters { append("data", query) }).textOrFail("Overpass")
        val root = Json.parseToJsonElement(reply).jsonObject
        // Overpass reports a timeout with status 200, a remark and only a part of the ways.
        root.text("remark")?.let { throw TooMuch("Overpass did not finish: $it") }
        return root.getValue("elements").jsonArray.mapNotNull { way(it.jsonObject) }
    }

    private fun way(element: JsonObject): Way? {
        val tags = element.child("tags") ?: return null
        val line = element["geometry"]?.jsonArray.orEmpty().mapNotNull { point ->
            (point as? JsonObject)?.let { LatLon(it.text("lat")?.toDoubleOrNull() ?: return@let null, it.text("lon")?.toDoubleOrNull() ?: return@let null) }
        }
        return Way(tags.text("tunnel"), tags.text("bridge"), tags.text("layer")?.toIntOrNull(), line).takeIf { line.size > 1 }
    }
}

/** A yabrp data server. It sees only the country. */
class SharedStructures(private val client: HttpClient, address: String) {
    private val url = address.trimEnd('/')

    /** Gives back the [known] file when the server has the same one. */
    suspend fun file(country: String, known: ByteArray?): ByteArray {
        val list = fileJson.decodeFromString<StructureList>(get("structures.json", MAX_LIST_BYTES).decodeToString())
        val entry = checkNotNull(list.countries.find { it.country == country }) { "$url has no tunnels for $country" }
        if (known != null && sha256(known) == entry.sha256) return known
        check(entry.size <= MAX_STRUCTURES_BYTES) { "The tunnels of $country are too large" }
        val bytes = get("structures/$country.json.gz", entry.size)
        check(sha256(bytes) == entry.sha256) { "The file with the tunnels of $country has a wrong checksum" }
        return bytes
    }

    /** Reads at most one byte more than [limit], so a wrong server cannot fill the memory. */
    private suspend fun get(path: String, limit: Int): ByteArray = client.prepareGet("$url/v1/$path").execute { reply ->
        check(reply.status.isSuccess()) { "$url answered with HTTP status ${reply.status.value}" }
        reply.bodyAsChannel().readBuffer(limit + 1L).readByteArray()
    }
}
