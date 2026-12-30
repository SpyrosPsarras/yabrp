package yabrp.server.places

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import yabrp.server.chargers.OSM_CREDIT
import yabrp.server.chargers.fileJson
import yabrp.server.files.About
import yabrp.server.files.FileKind
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val CHANGES = "yabrp kept only public toilets, places to eat, food shops, playgrounds, hotels and speed cameras, and of a building or an area only one corner."
private const val LONGEST_NAME = 100
private const val PLACES_FORMAT = 1
private const val MAX_PLACES_BYTES = 8_000_000
private const val MAX_UNPACKED_BYTES = 32_000_000
private const val LICENCE = "ODbL 1.0"
private const val LICENCE_URL = "https://opendatacommons.org/licenses/odbl/1-0/"

/** New kinds go at the end. A yabrp server leaves out kinds that it does not know. */
enum class PlaceKind { TOILETS, RESTAURANT, CAFE, FAST_FOOD, HOTEL, SPEED_CAMERA, SHOP, PLAYGROUND }

/**
 * [maxSpeed] and [direction] are only of a speed camera, as they are in OpenStreetMap. [direction] is where the camera looks, so mostly
 * against the cars. [heading] is where the cars that it measures drive, from its enforcement relation, 0 is north.
 */
data class OsmPlace(val kind: PlaceKind, val lat: Double, val lon: Double, val name: String? = null, val maxSpeed: String? = null, val direction: String? = null, val heading: Int? = null)

/** All places of one country, as `/v1/places/NO.json.gz`. The licence travels with the data. */
@Serializable
private class PlacesFile(
    val format: Int, val country: String, val licence: String, val licenceUrl: String, val credit: String, val changes: String,
    /**
     * By [PlaceKind]: `60.79123 11.06789 Name`. A speed camera has its limit and direction there, `80 310`, with a - for what is not
     * known, and the heading of its cars after them when it is known, `- - 130`. An older yabrp server reads only the first two.
     */
    val places: Map<String, List<String>>,
    /** False in a file from before the speed cameras got the heading of their cars. */
    val headings: Boolean = false,
)

private fun String.word() = filterNot { it.isWhitespace() }.take(20).ifEmpty { "-" }

private fun text(place: OsmPlace): String {
    val more = if (place.kind == PlaceKind.SPEED_CAMERA) "${place.maxSpeed.orEmpty().word()} ${place.direction.orEmpty().word()} ${place.heading ?: ""}" else place.name.orEmpty().trim().replace(Regex("\\s+"), " ").take(LONGEST_NAME)
    return String.format(Locale.ROOT, "%.5f %.5f %s", place.lat, place.lon, more).trimEnd()
}

/** The same places always give the same bytes. */
fun writePlaces(country: String, places: List<OsmPlace>): ByteArray {
    val texts = places.groupBy { it.kind }.toSortedMap().map { (kind, same) -> kind.name to same.map(::text).distinct().sorted() }.toMap()
    val bytes = ByteArrayOutputStream()
    GZIPOutputStream(bytes).use { it.write(fileJson.encodeToString(PlacesFile(PLACES_FORMAT, country, LICENCE, LICENCE_URL, OSM_CREDIT, CHANGES, texts, headings = true)).toByteArray()) }
    return bytes.toByteArray()
}

private fun unpack(gzip: ByteArray, country: String): PlacesFile {
    check(gzip.size <= MAX_PLACES_BYTES) { "The places of $country are too large" }
    val file = try {
        val text = GZIPInputStream(gzip.inputStream()).use { it.readNBytes(MAX_UNPACKED_BYTES + 1) }
        check(text.size <= MAX_UNPACKED_BYTES) { "The places of $country are too large" }
        fileJson.decodeFromString<PlacesFile>(text.decodeToString())
    } catch (e: IOException) {
        throw IllegalStateException("The places of $country have an unexpected format", e)
    } catch (e: SerializationException) {
        throw IllegalStateException("The places of $country have an unexpected format", e)
    }
    check(file.format == PLACES_FORMAT && file.country == country) { "The file with the places of $country is of another country or version" }
    return file
}

/** Whether the file has the heading of the speed cameras that have one. */
internal fun hasHeadings(gzip: ByteArray, country: String) = unpack(gzip, country).headings

/** Reads a file from the internet. Throws when anything in it cannot be right. */
fun readPlaces(gzip: ByteArray, country: String): List<OsmPlace> {
    return unpack(gzip, country).places.flatMap { (name, texts) ->
        // A newer data server can have more kinds.
        val kind = PlaceKind.entries.find { it.name == name } ?: return@flatMap emptyList()
        texts.map { text ->
            val parts = text.split(' ', limit = 3)
            val lat = parts[0].toDoubleOrNull()
            val lon = parts.getOrNull(1)?.toDoubleOrNull()
            check(lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) { "The file with the places of $country has an impossible one" }
            val more = parts.getOrNull(2)
            if (kind != PlaceKind.SPEED_CAMERA) return@map OsmPlace(kind, lat, lon, more?.take(LONGEST_NAME))
            val words = more.orEmpty().split(' ').map { part -> part.takeIf { it != "-" && it.isNotEmpty() } }
            OsmPlace(kind, lat, lon, null, words.firstOrNull(), words.getOrNull(1), words.getOrNull(2)?.toIntOrNull()?.takeIf { it in 0..359 })
        }
    }.also { check(it.isNotEmpty()) { "The file with the places of $country is empty" } }
}

/** The places as a kind of country file. */
val PLACE_FILES = FileKind("places", MAX_PLACES_BYTES) { bytes, country -> About("osm", LICENCE, LICENCE_URL, OSM_CREDIT, CHANGES, readPlaces(bytes, country).size) }
