package yabrp.server.chargers

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Raise it when an old yabrp server can no longer read the file, and serve the new one under /v2 next to /v1. */
const val FILE_FORMAT = 1

/** More than any country needs, and small enough for a server with little memory. */
const val MAX_FILE_BYTES = 8_000_000
private const val MAX_UNPACKED_BYTES = 32_000_000

private const val CHANGES = "yabrp kept only public stations and the fields that it needs."

/** What a data server has: `/v1/countries.json`. */
@Serializable
data class CountryList(val format: Int, val countries: List<CountryEntry>)

@Serializable
data class CountryEntry(
    val country: String,
    val source: String,
    val licence: String,
    val licenceUrl: String,
    val credit: String,
    val changes: String,
    /** How old the data is: when the source last answered, or the time of its map. ISO 8601. Not in the file itself, so that an unchanged country is an unchanged file. */
    val imported: String,
    val stations: Int,
    val size: Int,
    val sha256: String,
)

/** All chargers of one country from one source, as `/v1/chargers/NO.json.gz`. The licence travels with the data. */
@Serializable
data class CountryFile(
    val format: Int,
    val country: String,
    val source: String,
    val licence: String,
    val licenceUrl: String,
    val credit: String,
    val changes: String,
    val chargers: List<FileCharger>,
)

@Serializable
data class FileCharger(
    val id: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val network: String? = null,
    val connectors: List<FileConnector> = emptyList(),
    val updated: String? = null,
    /** Only when it is not the credit of the file. */
    val credit: String? = null,
)

@Serializable
data class FileConnector(val plug: Plug = Plug.OTHER, val kw: Double, val count: Int? = null)

internal val fileJson = Json {
    ignoreUnknownKeys = true
    // A plug type that this version does not know becomes OTHER.
    coerceInputValues = true
}

/** The same chargers always give the same bytes. */
fun writeCountryFile(country: String, source: Source, chargers: List<Charger>): ByteArray {
    val file = CountryFile(
        FILE_FORMAT, country, source.name, source.licence, source.licenceUrl, source.credit, CHANGES,
        chargers.sortedBy { it.id }.map { charger ->
            val network = cleanText(charger.network)
            FileCharger(
                charger.id, cleanText(charger.name) ?: network ?: "Charging station", charger.position.lat, charger.position.lon,
                network, charger.connectors.map { FileConnector(it.plug, it.powerKw, it.count) },
                charger.updated?.toString(), charger.attribution.takeIf { it != source.credit },
            )
        },
    )
    val bytes = ByteArrayOutputStream()
    GZIPOutputStream(bytes).use { it.write(fileJson.encodeToString(file).toByteArray()) }
    return bytes.toByteArray()
}

/** Reads a file from the internet. Throws when anything in it cannot be right. */
fun readCountryFile(gzip: ByteArray, country: String): CountryFile {
    val file = try {
        val text = GZIPInputStream(gzip.inputStream()).use { it.readNBytes(MAX_UNPACKED_BYTES + 1) }
        check(text.size <= MAX_UNPACKED_BYTES) { "The file for $country is too large" }
        fileJson.decodeFromString<CountryFile>(text.decodeToString())
    } catch (e: IOException) {
        throw IllegalStateException("The file for $country has an unexpected format", e)
    } catch (e: SerializationException) {
        throw IllegalStateException("The file for $country has an unexpected format", e)
    }
    check(file.format == FILE_FORMAT) { "The file for $country has format ${file.format}, this version reads $FILE_FORMAT" }
    check(file.country == country) { "The file for $country is of another country" }
    check(listOf(file.source, file.licence, file.credit).all(::isText)) { "The file for $country names no source or licence" }
    val id = Regex("${Regex.escape(file.source)}:[A-Za-z0-9_/-]{1,60}")
    for (charger in file.chargers) check(id.matches(charger.id) && isPossible(charger)) { "The file for $country has an impossible station" }
    check(file.chargers.distinctBy { it.id }.size == file.chargers.size) { "The file for $country has a station twice" }
    check(file.chargers.any { it.connectors.isNotEmpty() }) { "The file for $country has no charger with a known power" }
    return file
}

private fun isPossible(charger: FileCharger) = isText(charger.name) &&
    listOfNotNull(charger.network, charger.credit).all(::isText) &&
    charger.lat in -90.0..90.0 && charger.lon in -180.0..180.0 &&
    charger.connectors.size <= 1000 &&
    charger.connectors.all { it.kw > 0 && it.kw < 4000 && (it.count == null || it.count in 1..10_000) }

private fun isText(text: String) = text.isNotBlank() && text.length <= 500 && text.none { it.isISOControl() }

fun CountryFile.toChargers() = chargers.map { charger ->
    Charger(
        charger.id, charger.name, LatLon(charger.lat, charger.lon), charger.network,
        charger.connectors.map { Connector(it.plug, it.kw, it.count) },
        source, charger.credit ?: credit, charger.updated?.let(Instant::parse),
    )
}

/** An email address, or 8 or more digits with at most spaces and signs between them. */
private val contact = Regex("""\S@\S|\d(?:[\s().+/-]*\d){7}""")
private val invisible = Regex("""[\s\p{Cc}\p{Cf}]+""")

/** One line of at most 100 characters. Null when it holds contact details, which people also write into name fields. */
internal fun cleanText(text: String?): String? =
    text?.replace(invisible, " ")?.trim()?.takeUnless { it.isEmpty() || contact in it }?.take(100)?.trim()

fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
