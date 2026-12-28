package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.decodeToSequence
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import yabrp.server.plugs.plugId
import java.io.InputStream
import java.io.Reader
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.zip.GZIPInputStream

// The charging point registers that governments publish as open data. The files are up to 200 MB, so they are read as a stream.

internal const val BNETZA_CREDIT = "Bundesnetzagentur.de, Ladesäulenregister, CC BY 4.0"
internal const val NDW_CREDIT = "NDW, https://opendata.ndw.nu, CC0 1.0"
internal const val FINTRAFFIC_CREDIT = "Fintraffic / digitraffic.fi, CC BY 4.0"
internal const val VIALIETUVA_CREDIT = "Via Lietuva, ev.vialietuva.lt, CC BY 4.0"
internal const val IRVE_CREDIT = "Base nationale des IRVE, data.gouv.fr, Licence Ouverte"

/** AC plugs give no more than 63 A on three phases. */
private const val MAX_AC_KW = 43.0

/** Germany. The operators must register, so the plugs and the power are known. */
class BundesnetzagenturImporter(private val client: HttpClient) : ChargerImporter {
    override suspend fun chargers(country: String): List<Charger> {
        // The name of the file has its date, so only the page knows it.
        val page = client.get("https://www.bundesnetzagentur.de/DE/Fachthemen/ElektrizitaetundGas/E-Mobilitaet/start.html").textOrFail("Bundesnetzagentur")
        val file = checkNotNull(Regex("""https://data\.bundesnetzagentur\.de/[\w/-]*Ladesaeulenregister_BNetzA_[\d-]+\.csv""").find(page)) {
            "The page of the Bundesnetzagentur has no link to the list"
        }.value
        return client.download(file, "Bundesnetzagentur") { stream ->
            val rows = csv(stream.reader().buffered(), ';').dropWhile { it[0].trimStart('\uFEFF') != "Ladeeinrichtungs-ID" }.iterator()
            check(rows.hasNext()) { "The list of the Bundesnetzagentur has an unexpected format" }
            val head = rows.next()
            fun column(name: String) = head.indexOf(name).also { check(it >= 0) { "The list of the Bundesnetzagentur has no column $name" } }
            val (operator, shown, status, kw) = listOf("Betreiber", "Anzeigename (Karte)", "Status", "Nennleistung Ladeeinrichtung [kW]").map(::column)
            val (lat, lon, place) = listOf("Breitengrad", "Längengrad", "Standortbezeichnung").map(::column)
            val (street, number, town) = listOf("Straße", "Hausnummer", "Ort").map(::column)
            val points = head.indices.filter { head[it].startsWith("Steckertypen") }

            val stations = Stations("bnetza", BNETZA_CREDIT)
            for (row in rows) {
                if (row.size != head.size || row[status] != "In Betrieb") continue
                val position = position(row[lat], row[lon]) ?: continue
                val most = number(row[kw]) ?: continue
                val plugs = points.flatMap { point ->
                    val powers = row[point + 1].split(';').map(::number)
                    row[point].split(';').map { it.trim() }.filter { it.isNotEmpty() }.mapIndexedNotNull { i, plug ->
                        powers.getOrNull(i)?.let { Connector(plug(plug), minOf(it, most), null) }
                    }
                }
                val network = row[shown].ifBlank { row[operator] }
                val name = placeName(row[place], "${row[street]} ${row[number].takeUnless { it == "0" }.orEmpty()}", row[town])
                stations.add(row[operator] to position, row[0], name, position, network, plugs)
            }
            stations.all()
        }
    }

    private fun plug(name: String) = when {
        "Combo 2" in name -> Plug.CCS2
        "CHAdeMO" in name -> Plug.CHADEMO
        "Typ 2" in name -> Plug.TYPE2
        else -> Plug.OTHER
    }
}

/** A charging place in the OCPI format, with the fields that yabrp needs. The Netherlands and Lithuania name some of them differently. */
@Serializable
internal class OcpiLocation(
    val id: JsonPrimitive,
    val name: String? = null,
    val address: String? = null,
    val city: String? = null,
    val country: String? = null,
    val publish: Boolean = true,
    val operator: Operator? = null,
    val coordinates: Coordinates? = null,
    val evses: List<Evse> = emptyList(),
) {
    @Serializable
    class Operator(val name: String? = null)

    @Serializable
    class Coordinates(val latitude: String, val longitude: String)

    @Serializable
    class Evse(@SerialName("evse_id") val id: String? = null, val status: String? = null, @SerialName("last_updated") val updated: String? = null, val connectors: List<Socket> = emptyList())

    @Serializable
    class Socket(
        val standard: String? = null,
        @SerialName("power_type") val powerType: String? = null,
        @SerialName("max_voltage") val volts: Double? = null,
        @SerialName("max_amperage") val amperes: Double? = null,
        @SerialName("max_electric_power") val watts: Double? = null,
    )
}

/** The volts are those between a phase and neutral, as OCPI has it. */
private fun kilowatts(powerType: String?, watts: Double?, volts: Double?, amperes: Double?) = when {
    watts != null && watts > 0 -> watts / 1000
    volts == null || amperes == null -> null
    powerType == "AC_3_PHASE" -> volts * amperes * 3 / 1000
    powerType == "AC_1_PHASE" -> volts * amperes / 1000
    else -> null
}

private val ocpiPlugs = mapOf("IEC_62196_T2" to Plug.TYPE2, "IEC_62196_T2_COMBO" to Plug.CCS2, "CHADEMO" to Plug.CHADEMO)
private val notThere = setOf("REMOVED", "PLANNED", "INOPERATIVE")
private val fast = setOf(Plug.CCS2, Plug.CHADEMO)

internal val OcpiLocation.Socket.isFast get() = ocpiPlugs[standard] in fast

/** Only a fast plug keeps its ID. Nobody plans a trip by a free slow one, and there are 20 times as many. */
private fun connector(plug: Plug, kw: Double, id: String?) = Connector(plug, kw, null, if (plug in fast) listOfNotNull(plugId(id)) else emptyList())

@OptIn(ExperimentalSerializationApi::class)
internal fun ocpiLocations(stream: InputStream): Sequence<OcpiLocation> = fileJson.decodeToSequence<OcpiLocation>(stream.buffered(), DecodeSequenceMode.ARRAY_WRAPPED)

private fun Stations.add(location: OcpiLocation) {
    val position = location.coordinates?.let { position(it.latitude, it.longitude) } ?: return
    val plugs = location.evses.filter { it.status !in notThere }.flatMap { evse ->
        evse.connectors.mapNotNull { socket -> kilowatts(socket.powerType, socket.watts, socket.volts, socket.amperes)?.let { connector(ocpiPlugs[socket.standard] ?: Plug.OTHER, it, evse.id) } }
    }
    add(location.id.content, location.id.content, placeName(location.name, location.address, location.city), position, location.operator?.name, plugs)
}

/** The Netherlands. All public charging points, from the national road data office. */
class NdwImporter(private val client: HttpClient) : ChargerImporter {
    override suspend fun chargers(country: String): List<Charger> =
        client.download("https://opendata.ndw.nu/charging_point_locations_ocpi.json.gz", "NDW") { stream ->
            Stations("ndw", NDW_CREDIT).apply { for (location in ocpiLocations(GZIPInputStream(stream))) if (location.country == "NLD" && location.publish) add(location) }.all()
        }
}

/** All in one answer. The pages have 100 places otherwise. */
internal const val LITHUANIA_URL = "https://ev.vialietuva.lt/ocpi/2.3.0/locations?limit=10000"

@Serializable
private class LithuanianFile(val timestamp: String, val data: List<OcpiLocation>)

/** When it was made, and the places. */
@OptIn(ExperimentalSerializationApi::class)
internal fun lithuanianFile(stream: InputStream): Pair<String, List<OcpiLocation>> = fileJson.decodeFromStream<LithuanianFile>(stream).let { it.timestamp to it.data }

/** Lithuania, from the national road company. */
class LithuaniaImporter(private val client: HttpClient) : ChargerImporter {
    override suspend fun chargers(country: String): List<Charger> = client.download(LITHUANIA_URL, "Via Lietuva") { stream ->
        Stations("vialietuva", VIALIETUVA_CREDIT).apply { for (location in lithuanianFile(stream).second) if (location.publish) add(location) }.all()
    }
}

/** Finland, from Fintraffic. */
class FinlandImporter(private val client: HttpClient) : ChargerImporter {
    @Serializable
    private class File(val features: List<Feature>)

    @Serializable
    private class Feature(val geometry: Geometry, val properties: Place)

    @Serializable
    private class Geometry(val coordinates: List<Double>)

    @Serializable
    private class Place(val id: String, val name: String? = null, val operator: Operator? = null, val address: Address? = null, val evses: List<Evse> = emptyList())

    @Serializable
    private class Operator(val details: Details? = null)

    @Serializable
    private class Details(val name: String? = null)

    @Serializable
    private class Address(val street: String? = null, val city: String? = null)

    @Serializable
    private class Evse(val id: String, val connectors: List<Socket> = emptyList())

    @Serializable
    private class Socket(val standard: String? = null, val powerType: String? = null, val maxVoltage: Double? = null, val maxAmperage: Double? = null, val maxElectricPower: Double? = null)

    @OptIn(ExperimentalSerializationApi::class)
    override suspend fun chargers(country: String): List<Charger> =
        client.download("https://afir.digitraffic.fi/api/charging-network/v1/locations/all", "Fintraffic") { stream ->
            val stations = Stations("fintraffic", FINTRAFFIC_CREDIT)
            for (feature in fileJson.decodeFromStream<File>(stream).features) {
                val place = feature.properties
                val (lon, lat) = feature.geometry.coordinates.takeIf { it.size >= 2 } ?: continue
                val position = position("$lat", "$lon") ?: continue
                val plugs = place.evses.flatMap { evse ->
                    evse.connectors.mapNotNull { socket -> kilowatts(socket.powerType, socket.maxElectricPower, socket.maxVoltage, socket.maxAmperage)?.let { connector(ocpiPlugs[socket.standard] ?: Plug.OTHER, it, evse.id) } }
                }
                stations.add(place.id, place.id, placeName(place.name, place.address?.street, place.address?.city), position, place.operator?.details?.name, plugs)
            }
            stations.all()
        }
}

/** France. The national list puts the files of all operators together, so a point can be in it twice. */
class IrveImporter(private val client: HttpClient) : ChargerImporter {
    override suspend fun chargers(country: String): List<Charger> =
        client.download("https://www.data.gouv.fr/api/1/datasets/r/eb76d20a-8501-400e-b336-d85724de5435", "data.gouv.fr") { stream ->
            val rows = csv(stream.reader().buffered(), ',').iterator()
            check(rows.hasNext()) { "The French list is empty" }
            val head = rows.next().withIndex().associate { (index, name) -> name.trimStart('\uFEFF') to index }
            val stations = Stations("irve", IRVE_CREDIT)
            val seen = mutableSetOf<String>()
            for (row in rows) {
                if (row.size != head.size) continue
                fun field(name: String) = row[checkNotNull(head[name]) { "The French list has no column $name" }].trim()
                fun yes(name: String) = field(name).lowercase() in setOf("true", "1")
                val id = field("id_station_itinerance")
                // Without the official ID nobody can tell whether another file has the same point.
                if (!id.startsWith("FR") || !seen.add(field("id_pdc_itinerance"))) continue
                if (field("condition_acces") == "Accès réservé" || yes("station_deux_roues")) continue
                val position = position(field("consolidated_latitude"), field("consolidated_longitude")) ?: continue
                val kw = number(field("puissance_nominale")) ?: continue
                val plugs = buildList {
                    if (yes("prise_type_combo_ccs")) add(connector(Plug.CCS2, kw, field("id_pdc_itinerance")))
                    if (yes("prise_type_chademo")) add(connector(Plug.CHADEMO, kw, field("id_pdc_itinerance")))
                    if (yes("prise_type_2")) add(Connector(Plug.TYPE2, minOf(kw, MAX_AC_KW), null))
                }
                val network = field("nom_enseigne").ifEmpty { field("nom_operateur") }
                val updated = runCatching { LocalDate.parse(field("date_maj")).atStartOfDay().toInstant(ZoneOffset.UTC) }.getOrNull()
                stations.add(id, id, placeName(field("nom_station"), field("adresse_station"), ""), position, network, plugs, updated)
            }
            stations.all()
        }
}

private val legalForm = Regex("""[\s,]+((?i:gmbh|mbh)|AG|SE|KG|OHG|UG|eG|e\.? ?K\.?|e\.Kfm\.|B\.?V\.?|N\.?V\.?|SAS|SA|A/S|AS|AB|\(haftungsbeschränkt\)|&|und|Co\.? ?KG|Co\.?)$""")
private val country = Regex("""\s+(Deutschland|Germany|Nederland|Netherlands|France)$""")

/** "Fastned Deutschland GmbH & Co. KG" has Fastned on its sign. */
internal fun brand(company: String): String {
    val name = generateSequence(company.trim()) { it.replace(legalForm, "") }.zipWithNext().first { (before, after) -> before == after }.first
    return name.replace(country, "")
}

private val word = Regex("""\p{L}{4}""")
private val code = Regex("""[_*]|\d{4}|\d\p{Lu}\d""")
private val anyPlace = Regex("""(?i)(.*[\s-])?(parkplatz|tankstelle|ladestation)""")

/** What the register calls the place, when a driver can read it, else the street. With the town. */
private fun placeName(place: String?, street: String?, town: String?): String {
    val known = place.orEmpty().trim().takeIf { word in it && code !in it && !anyPlace.matches(it) } ?: street.orEmpty().trim()
    val where = town.orEmpty().trim()
    return if (known.contains(where, ignoreCase = true)) known else listOf(known, where).filter { it.isNotEmpty() }.joinToString()
}

/** Puts the rows of a register together. Rows with the same key are one station. */
private class Stations(private val source: String, private val credit: String) {
    private val stations = LinkedHashMap<Any, Charger>()

    fun add(key: Any, id: String, name: String?, position: LatLon, network: String?, plugs: List<Connector>, updated: java.time.Instant? = null) {
        val full = "$source:${id.replace(Regex("[^A-Za-z0-9_/-]"), "_").take(60)}"
        val old = stations[key]
        stations[key] = when {
            old == null -> Charger(full, name.orEmpty().trim().ifEmpty { "Charging station" }, position, network?.let(::brand)?.ifEmpty { null }, plugs, source, credit, updated)
            // The smallest ID, so that the order of the rows does not matter.
            else -> old.copy(id = minOf(old.id, full), connectors = old.connectors + plugs)
        }
    }

    fun all() = stations.values.map { station ->
        station.copy(connectors = station.connectors.filter { it.powerKw > 0 && it.powerKw < 4000 }
            .groupBy { it.plug to it.powerKw }.map { (_, same) -> same.first().copy(count = same.size, ids = same.flatMap { it.ids }.distinct()) })
    }.distinctBy { it.id }
}

/** Loads an open file, zipped where the server can. Fintraffic zips always and asks for the name of the program. */
internal suspend fun <T> HttpClient.download(url: String, source: String, read: (InputStream) -> T): T = download(url, source) { _, stream -> read(stream) }

internal suspend fun <T> HttpClient.download(url: String, source: String, read: (HttpResponse, InputStream) -> T): T = withContext(Dispatchers.IO) {
    val request = prepareGet(url) {
        header(HttpHeaders.AcceptEncoding, "gzip")
        if ("digitraffic.fi" in url) header("Digitraffic-User", "yabrp")
    }
    request.execute { reply ->
        check(reply.status.isSuccess()) { "$source answered with HTTP status ${reply.status.value}" }
        val stream = reply.bodyAsChannel().toInputStream()
        (if (reply.headers[HttpHeaders.ContentEncoding] == "gzip") GZIPInputStream(stream) else stream).use { read(reply, it) }
    }
}

private fun number(text: String) = text.trim().replace(',', '.').toDoubleOrNull()

private fun position(lat: String, lon: String): LatLon? {
    val place = LatLon(number(lat) ?: return null, number(lon) ?: return null)
    return place.takeIf { it.lat in -90.0..90.0 && it.lon in -180.0..180.0 && (it.lat != 0.0 || it.lon != 0.0) }
}

/** The rows of a CSV file. A field in quotes can hold separators, lines and doubled quotes. */
internal fun csv(reader: Reader, separator: Char): Sequence<List<String>> = sequence {
    val row = mutableListOf<String>()
    val field = StringBuilder()
    var quoted = false
    var next = reader.read()
    while (next != -1) {
        val char = next.toChar()
        next = reader.read()
        when {
            quoted && char == '"' && next == '"'.code -> { field.append('"'); next = reader.read() }
            char == '"' -> quoted = !quoted
            quoted -> field.append(char)
            char == separator -> { row += field.toString(); field.clear() }
            char == '\n' -> { yield(row + field.toString()); row.clear(); field.clear() }
            char != '\r' -> field.append(char)
        }
    }
    if (row.isNotEmpty() || field.isNotEmpty()) yield(row + field.toString())
}
