package yabrp.server.chargers

import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import yabrp.server.planner.ASSUMED_KW
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal const val OSM_CREDIT = "© OpenStreetMap contributors, ODbL 1.0, https://www.openstreetmap.org/copyright"

private val cacheTime = Duration.ofDays(1)

private val plugs = mapOf(
    "type2" to Plug.TYPE2,
    "type2_cable" to Plug.TYPE2,
    "type2_combo" to Plug.CCS2,
    "tesla_supercharger_ccs" to Plug.CCS2,
    "chademo" to Plug.CHADEMO,
)
private val fast = setOf(Plug.CCS2, Plug.CHADEMO)
private val socket = Regex("socket:([a-z0-9_]+)")
private val power = Regex("""(\d+(?:[.,]\d+)?)\s*(kw|w)?""", RegexOption.IGNORE_CASE)
private val publicAccess = setOf(null, "yes", "permissive", "public", "customers")

/** The lines of an element, not those of its tags. */
private val mapper = Regex("""(?m)^ {2}"(?:user|uid|changeset)": .*\n""")

/** An old import from NOBIL put the names of the Swedish stations there. Other descriptions are about plugs or payment. */
private val noPlace = Regex("""\d\s*x|\d\s*kw|type\s*-?\s*[12]|https?:|\n""", RegexOption.IGNORE_CASE)
private fun saysWhere(description: String) = description.length <= 60 && noPlace !in description

/** OpenStreetMap charging stations through an Overpass server. Needs no key. */
class OsmImporter(private val client: HttpClient, private val url: String, private val cacheDir: Path) : ChargerImporter {
    /** The server can be days behind OpenStreetMap, and says so. */
    override var asOf: Instant? = null
        private set

    override suspend fun chargers(country: String): List<Charger> {
        val file = cacheDir.resolve("osm-$country.json")
        cached(file)?.let { return parse(it) }
        val query = """
            [out:json][timeout:180];
            area["ISO3166-1"="$country"][admin_level=2]->.country;
            nwr[amenity=charging_station](area.country);
            out center meta;
        """.trimIndent()
        // The mappers are nobody's business here.
        val reply = Overpass(client, url).ask(query).replace(mapper, "")
        val chargers = parse(reply)
        check(chargers.isNotEmpty()) { "Overpass has no chargers for $country" }
        withContext(Dispatchers.IO) {
            cacheDir.createDirectories()
            // Moved into place, so that a stopped import leaves no half file.
            cacheDir.resolve("osm-$country.tmp").apply { writeText(reply) }.moveTo(file, overwrite = true)
        }
        return chargers
    }

    private suspend fun cached(file: Path) = withContext(Dispatchers.IO) {
        val fresh = file.exists() && file.getLastModifiedTime().toInstant() > Instant.now() - cacheTime
        if (fresh) file.readText() else null
    }

    private fun parse(reply: String): List<Charger> {
        val root = Json.parseToJsonElement(reply).jsonObject
        // Overpass reports a timeout with status 200, a remark and only a part of the stations.
        root.text("remark")?.let { error("Overpass did not finish: $it") }
        asOf = root.child("osm3s")?.text("timestamp_osm_base")?.let { runCatching { Instant.parse(it) }.getOrNull() }
        return root.getValue("elements").jsonArray.mapNotNull { charger(it.jsonObject) }
    }

    private fun charger(element: JsonObject): Charger? {
        val tags = element.child("tags") ?: return null
        if (tags.text("access") !in publicAccess || tags.text("motorcar") == "no") return null
        val place = element.child("center") ?: element
        val network = tags.text("brand") ?: tags.text("network") ?: tags.text("operator")
        return Charger(
            id = "osm:${element.text("type")}/${element.text("id")}",
            name = tags.text("name") ?: tags.text("description")?.takeIf(::saysWhere) ?: network ?: "Charging station",
            position = LatLon(
                place.text("lat")?.toDoubleOrNull() ?: return null,
                place.text("lon")?.toDoubleOrNull() ?: return null,
            ),
            network = network,
            connectors = tags.keys.flatMap { connectors(tags, it) },
            source = "osm",
            attribution = OSM_CREDIT,
            updated = element.text("timestamp")?.let { runCatching { Instant.parse(it) }.getOrNull() },
        )
    }

    /** `socket:type2_combo=4;12` with `socket:type2_combo:output=400 kW;300 kW` is 4 of 400 kW and 12 of 300 kW. */
    private fun connectors(tags: JsonObject, tag: String): List<Connector> {
        val name = socket.matchEntire(tag)?.groupValues?.get(1) ?: return emptyList()
        val counts = tags.text(tag).orEmpty().split(';').map { it.trim() }
        if (counts == listOf("no") || counts == listOf("0")) return emptyList()
        // "62,5 kW" is one power, and "300 kW, 400 kW" are two.
        val powers = tags.text("$tag:output").orEmpty().split(";", ", ").map { kilowatts(it.trim()) }
        val plug = plugs[name] ?: Plug.OTHER
        if (powers.all { it == null } && plug in fast) {
            val count = counts.singleOrNull()?.toIntOrNull()
            val station = tags.text("charging_station:output")?.let(::kilowatts).takeIf { plug == Plug.CCS2 }
            return listOf(Connector(plug, station ?: ASSUMED_KW, count, powerKnown = station != null))
        }
        return powers.mapIndexedNotNull { index, power ->
            val count = if (counts.size == powers.size) counts[index].toIntOrNull() else null
            power?.let { Connector(plug, it, count) }
        }
    }

    private fun kilowatts(text: String): Double? {
        val (number, unit) = power.matchEntire(text)?.destructured ?: return null
        val value = number.replace(',', '.').toDouble()
        // The strongest truck chargers have less than 4 MW. More is a typing error.
        return (if (unit.lowercase() == "w") value / 1000 else value).takeIf { it > 0 && it < 4000 }
    }
}
