package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import java.time.Instant

/** Connection type numbers of the Open Charge Map reference data. */
private val plugs = mapOf("2" to Plug.CHADEMO, "25" to Plug.TYPE2, "1036" to Plug.TYPE2, "33" to Plug.CCS2)

/** Restricted access, notice required. */
private val privateUsage = setOf("2", "3")

private val openLicence = Regex("""\bCC[- ]?0\b|\bCC[- ]BY\b|/licenses/by/|Creative Commons Attribution|Open Government Licence""", RegexOption.IGNORE_CASE)
private val limitedLicence = Regex("""\b(NC|SA|ND)\b|NonCommercial|ShareAlike|NoDeriv""", RegexOption.IGNORE_CASE)

/**
 * Open Charge Map, one country.
 * Written from the API description 3.1. It never ran against the real service, because there is no key yet.
 */
class OcmImporter(
    private val client: HttpClient,
    private val apiKey: String,
    private val forSharing: Boolean = false,
) : ChargerImporter {
    override suspend fun chargers(country: String): List<Charger> {
        val sites = mutableListOf<JsonObject>()
        var last = 0L
        // The server cuts long replies without saying so. Only an empty page is the end.
        while (true) {
            val page = page(country, last)
            if (page.isEmpty()) break
            sites += page
            val next = page.maxOf { checkNotNull(it.text("ID")?.toLongOrNull()) { "Open Charge Map sent a site without an ID" } }
            check(next > last) { "Open Charge Map sent the same page twice" }
            last = next
        }
        return sites.mapNotNull(::charger)
    }

    private suspend fun page(country: String, after: Long): List<JsonObject> {
        val reply = client.get("https://api.openchargemap.io/v3/poi") {
            header("X-API-Key", apiKey)
            parameter("countrycode", country)
            parameter("maxresults", 10_000)
            parameter("sortby", "id_asc")
            parameter("greaterthanid", after)
            // Without empty fields, but with the names of operator and data provider.
            parameter("verbose", false)
        }
        return Json.parseToJsonElement(reply.textOrFail("Open Charge Map")).jsonArray.map { it.jsonObject }
    }

    private fun charger(site: JsonObject): Charger? {
        val address = site.child("AddressInfo") ?: return null
        if (closed(site) || site.text("UsageTypeID") in privateUsage) return null
        val network = site.child("OperatorInfo")?.title()
        val provider = site.child("DataProvider")
        if (forSharing && !mayBeShared(provider)) return null
        return Charger(
            id = "ocm:${site.text("ID")}",
            name = address.title() ?: network ?: "Charging station",
            position = LatLon(
                address.text("Latitude")?.toDoubleOrNull() ?: return null,
                address.text("Longitude")?.toDoubleOrNull() ?: return null,
            ),
            network = network,
            connectors = (site["Connections"] as? JsonArray).orEmpty().mapNotNull { connector(it.jsonObject) },
            source = "ocm",
            // Imported sites keep the licence of their provider.
            attribution = listOfNotNull("Open Charge Map", provider?.title(), provider?.text("License")).joinToString(),
            updated = site.text("DateLastStatusUpdate")?.let { runCatching { Instant.parse(it) }.getOrNull() },
        )
    }

    /** The flag alone is not enough: Open Charge Map also sets it for a provider with a non-commercial licence. */
    private fun mayBeShared(provider: JsonObject?): Boolean {
        val licence = provider?.text("License") ?: return false
        return provider.text("IsOpenDataLicensed") == "true" && openLicence in licence && limitedLicence !in licence
    }

    private fun connector(connection: JsonObject): Connector? {
        val power = connection.text("PowerKW")?.toDoubleOrNull()?.takeIf { it > 0 }
        if (power == null || closed(connection)) return null
        val count = connection.text("Quantity")?.toIntOrNull()?.takeIf { it > 0 }
        return Connector(plugs[connection.text("ConnectionTypeID")] ?: Plug.OTHER, power, count)
    }

    private fun closed(item: JsonObject) = item.child("StatusType")?.text("IsOperational") == "false"

    /** The API description says "description" where the server's source code says "Title". */
    private fun JsonObject.title() = text("Title") ?: text("description")
}
