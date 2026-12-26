package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.http.parameters
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal const val NOBIL_CREDIT = "NOBIL by Enova, CC BY 4.0, https://nobil.no"

/** With the country codes that NOBIL uses. */
internal val nobilCountries = mapOf("NO" to "NOR", "SE" to "SWE")

// Attribute and value numbers from https://nobil.no/admin/attributes.php
private const val AVAILABILITY = "2"
private const val CONNECTOR = "4"
private const val CAPACITY = "5"
private const val VEHICLE = "17"

private val plugs = mapOf(
    "30" to Plug.CHADEMO,
    "32" to Plug.TYPE2,
    "39" to Plug.CCS2,
    "50" to Plug.TYPE2, // Type 2 + Schuko
    "60" to Plug.TYPE2, // Type 1 / Type 2
)
private val gas = setOf("70", "82")
private val notForCars = setOf("7", "8", "9", "10", "13", "14", "16", "20")

/** Employees, by appointment, residents. */
private val notPublic = setOf("3", "4", "5")

/** Capacities whose text can be only volts and amperes. The others say "150 kW DC". */
private val kilowatts = mapOf(
    "7" to 3.6, "8" to 7.4, "10" to 11.0, "11" to 22.0, "12" to 43.0, "13" to 50.0,
    "16" to 6.4, "17" to 12.7, "18" to 25.1, "19" to 20.0, "22" to 135.0, "23" to 100.0,
)
private val power = Regex("""(\d+(?:[.,]\d+)?)\s*kW""", RegexOption.IGNORE_CASE)
private val updatedFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

/**
 * The NOBIL data export of one country.
 * Written from the API documentation of 2026-08-16. It never ran against the real service, because there is no key yet.
 */
class NobilImporter(private val client: HttpClient, private val apiKey: String) : ChargerImporter {
    override suspend fun chargers(country: String): List<Charger> {
        // As a form, so that the key is not in the address, which error messages and proxies show.
        val form = parameters {
            append("apikey", apiKey)
            append("countrycode", nobilCountries.getValue(country))
            append("format", "json")
            append("file", "false")
        }
        val reply = client.submitForm("https://nobil.no/api/server/datadump.php", form).textOrFail("NOBIL")
        // shortcut: the whole reply is in memory, read it as a stream if a country does not fit.
        val stations = Json.parseToJsonElement(reply).jsonObject["chargerstations"] as? JsonArray
        return checkNotNull(stations) { "NOBIL sent no station list. Is the key right?" }
            .mapNotNull { charger(it.jsonObject) }
    }

    private fun charger(station: JsonObject): Charger? {
        val facts = station.child("csmd") ?: return null
        val attributes = station.child("attr")
        if (facts.text("Active") == "false") return null
        if (attributes?.child("st")?.value(AVAILABILITY) in notPublic) return null
        return Charger(
            id = "nobil:${facts.text("International_id") ?: return null}",
            name = facts.text("name") ?: "Charging station",
            position = position(facts.text("Position")) ?: return null,
            network = facts.text("Owned_by"),
            connectors = connectors(attributes?.child("conn")),
            source = "nobil",
            attribution = NOBIL_CREDIT,
            // The documentation does not name the time zone. Norwegian time is a guess.
            updated = facts.text("Updated")?.let {
                runCatching { LocalDateTime.parse(it, updatedFormat).atZone(ZoneId.of("Europe/Oslo")).toInstant() }.getOrNull()
            },
        )
    }

    /** "(59.87447,10.49982)" */
    private fun position(text: String?): LatLon? {
        val numbers = text.orEmpty().trim('(', ')').split(',').mapNotNull { it.trim().toDoubleOrNull() }
        return if (numbers.size == 2 && numbers != listOf(0.0, 0.0)) LatLon(numbers[0], numbers[1]) else null
    }

    private fun connectors(block: JsonObject?): List<Connector> {
        if (block == null) return emptyList()
        // The documented example has the attributes directly in the block, without a number per connector.
        val flat = block.values.any { it is JsonObject && "attrtypeid" in it }
        if (flat) return listOfNotNull(connector(block))
        return block.values.mapNotNull { (it as? JsonObject)?.let(::connector) }
            .groupingBy { it }.eachCount()
            .map { (connector, count) -> connector.copy(count = count) }
    }

    private fun connector(attributes: JsonObject): Connector? {
        val plug = attributes.value(CONNECTOR)
        if (plug in gas || attributes.value(VEHICLE) in notForCars) return null
        val text = attributes.child(CAPACITY)?.text("trans").orEmpty()
        val kilowatts = power.find(text)?.groupValues?.get(1)?.replace(',', '.')?.toDouble()
            ?: kilowatts[attributes.value(CAPACITY)]
        return kilowatts?.takeIf { it > 0 }?.let { Connector(plugs[plug] ?: Plug.OTHER, it, null) }
    }

    private fun JsonObject.value(attribute: String) = child(attribute)?.text("attrvalid")
}
